package voice.core.collectionSave

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import voice.core.online.ExportedTrack
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Mp3ExtrasTest {
  @get:Rule val temp = TemporaryFolder()
  private val mpeg = byteArrayOf(-1, -5, -112, 0) + ByteArray(413)
  private val art = byteArrayOf(-1, -40, -1) + ByteArray(500) { it.toByte() }
  private val lyrics = "[00:01.20]第一行\n[00:05.03]第二行\n"

  private fun stage(prefix: ByteArray = byteArrayOf()): ExportedTrack {
    val dir = temp.newFolder()
    val audio = File(dir, "song.mp3").apply { writeBytes(prefix + mpeg) }
    val lrc = File(dir, "song.lrc").apply { writeText(lyrics) }
    val jpg = File(dir, "song.jpg").apply { writeBytes(art) }
    return ExportedTrack(audio, listOf(lrc, jpg), partial = true)
  }

  @Test
  fun newTagEmbedsBothExtrasAndKeepsOriginalStream() {
    val source = stage()
    val saved = source.embedMp3Extras()
    assertTrue(saved.partial)
    assertTrue(saved.extras.isEmpty())
    assertEquals(source.audio.name, saved.audio.name)
    assertContentEquals(mpeg, source.audio.readBytes())
    val bytes = saved.audio.readBytes()
    assertEquals(4, bytes[3].toInt())
    val length = (6..9).fold(0) { n, i -> n * 128 + bytes[i] }
    assertContentEquals(mpeg, bytes.copyOfRange(length + 10, bytes.size))
    val frames = id3ArtworkAndLyrics(bytes.copyOf(length + 10))
    assertContentEquals("\u0003und\u0000$lyrics".encodeToByteArray(), frames["USLT"])
    assertContentEquals("\u0000image/jpeg\u0000\u0003\u0000".encodeToByteArray() + art, frames["APIC"])
    assertTrue(id3ArtworkAndLyrics(bytes.copyOf(length + 9)).isEmpty())
  }

  @Test
  fun retainsVersionAndExistingFramesWithPadding() {
    val title = "TIT2".encodeToByteArray() + byteArrayOf(0, 0, 0, 2, 0, 0, 0, 65)
    val tag = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, 24) + title + ByteArray(12)
    val saved = stage(tag).embedMp3Extras()
    val bytes = saved.audio.readBytes()
    assertEquals(3, bytes[3].toInt())
    assertContentEquals(title, bytes.copyOfRange(10, 10 + title.size))
    val frames = id3ArtworkAndLyrics(bytes)
    assertContentEquals("\u0001und\u0000\u0000".encodeToByteArray() + lyrics.toByteArray(Charsets.UTF_16), frames["USLT"])
    assertContentEquals("\u0000image/jpeg\u0000\u0003\u0000".encodeToByteArray() + art, frames["APIC"])
  }

  @Test
  fun existingLyricsStayIntactAndNewLyricsRemainExternal() {
    val source = stage()
    val lrc = source.extras.first()
    val first = source.copy(extras = listOf(lrc)).embedMp3Extras()
    lrc.writeText("[00:04.00]新歌词")
    val second = first.copy(extras = source.extras).embedMp3Extras()
    assertEquals(listOf(lrc), second.extras)
    val frames = id3ArtworkAndLyrics(second.audio.readBytes())
    assertContentEquals("\u0003und\u0000$lyrics".encodeToByteArray(), frames["USLT"])
    assertTrue("APIC" in frames)
  }

  @Test
  fun jpegSidecarIsEmbeddedAsJpegMime() {
    val source = stage().let { track ->
      val jpeg = File(track.audio.parentFile, "song.jpeg").apply { writeBytes(art) }
      track.copy(extras = listOf(jpeg))
    }
    val saved = source.embedMp3Extras()
    assertTrue(saved.extras.isEmpty())
    assertContentEquals(
      "\u0000image/jpeg\u0000\u0003\u0000".encodeToByteArray() + art,
      id3ArtworkAndLyrics(saved.audio.readBytes())["APIC"],
    )
  }

  @Test
  fun unsafeTagsKeepOriginalAndBothExtras() {
    val header = "ID3".encodeToByteArray()
    for (tag in listOf(
      header + byteArrayOf(4, 0, 16, 0, 0, 0, 0),
      header + byteArrayOf(3, 0, 0, 0, 0, 0, -1),
      header + byteArrayOf(4, 0, 0, 0, 0, 0, 10) + "APIC".encodeToByteArray() + byteArrayOf(0, 0, 0, 1, 0, 0),
      header + byteArrayOf(4, 0, 0, 127, 127, 127, 127),
    )) {
      val track = stage(tag)
      assertSame(track, track.embedMp3Extras())
      assertTrue(id3ArtworkAndLyrics(tag).isEmpty())
    }
  }
}
