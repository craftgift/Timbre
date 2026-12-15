package voice.core.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TrackSidecarsTest {
  private val files = listOf("歌手 - A.1.LRC", "歌手 - A.1.png", "歌手 - A.1.JPG", "歌手 - A.2.webp", "cover.jpeg")
  private val index = TrackSidecarIndex(files) { it }

  @Test
  fun matchesOnlyTheExactStemAndUsesAPredictableCoverOrder() {
    assertEquals(files[0], index.lyrics("歌手 - A.1.mp3"))
    assertEquals(files[2], index.cover("歌手 - A.1.mp3"))
    assertEquals(files[3], index.cover("歌手 - A.2.flac"))
    assertNull(index.lyrics("歌手 - a.1.mp3"))
    assertNull(index.cover("歌手 - A.mp3"))
  }

  @Test
  fun readsOnlyMissingMetadataFromMp3() = runTest {
    val limits = mutableListOf<Int>()
    val full = readTrackSidecars("歌手 - A.1.MP3", index, { file, limit ->
      limits += limit
      file.encodeToByteArray()
    }) { error("unexpected audio request") }
    assertEquals(listOf(512 * 1024, 4 * 1024 * 1024), limits)
    assertContentEquals(files[0].encodeToByteArray(), full.lyrics)
    assertContentEquals(files[2].encodeToByteArray(), full.cover)
    assertNull(full.mp3Header)
    val partial = readTrackSidecars("歌手 - A.1.mp3", index, { file, _ ->
      if (file == files[0]) throw IOException()
      byteArrayOf(1)
    }) { byteArrayOf(2) }
    assertContentEquals(byteArrayOf(1), partial.cover)
    assertContentEquals(byteArrayOf(2), partial.mp3Header)
    assertFailsWith<CancellationException> {
      readTrackSidecars("歌手 - A.1.mp3", index, { _, _ -> throw CancellationException() }) { null }
    }
  }

  @Test
  fun readsOnlyTheDeclaredId3TagAndRejectsOversizeOrInvalidTagSizes() {
    val tag = byteArrayOf(73, 68, 51, 3, 0, 0, 0, 0, 0, 1, 42)
    val stream = (tag + byteArrayOf(7, 8)).inputStream()
    assertContentEquals(tag, stream.readId3Header())
    assertEquals(2, stream.available())
    tag[6] = 127
    tag[7] = 127
    tag[8] = 127
    tag[9] = 127
    assertNull(tag.inputStream().readId3Header())
    tag[6] = -1
    assertNull(tag.inputStream().readId3Header())
  }
}
