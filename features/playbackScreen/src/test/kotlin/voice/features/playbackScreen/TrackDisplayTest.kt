package voice.features.playbackScreen

import voice.core.data.TrackSidecars
import voice.core.online.OnlineSubtitleCue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class TrackDisplayTest {
  @Test
  fun `embedded Chinese lyrics and cover in both tag versions`() {
    for (version in 3..4) {
      val display = TrackSidecars(mp3Header = tag(version)).display()
      assertContentEquals(byteArrayOf(1, 2), display.cover)
      assertEquals(listOf(OnlineSubtitleCue(1250, Long.MAX_VALUE, "中文")), display.cues)
    }
  }

  @Test
  fun `external files take priority and equal timestamps merge`() {
    val display = TrackSidecars(
      lyrics = "[offset:100]\n[00:02.1][00:01.100]原文\n[00:01.1]译文".toByteArray(Charsets.UTF_16),
      cover = byteArrayOf(9),
      mp3Header = tag(4),
    ).display()
    assertContentEquals(byteArrayOf(9), display.cover)
    assertEquals(listOf(OnlineSubtitleCue(1000, 2000, "原文\n译文"), OnlineSubtitleCue(2000, Long.MAX_VALUE, "原文")), display.cues)
  }

  @Test
  fun `missing and truncated tags give an empty display`() {
    assertEquals(TrackDisplay(), TrackSidecars().display())
    val bytes = tag(4)
    for (size in bytes.indices) assertEquals(TrackDisplay(), TrackSidecars(mp3Header = bytes.copyOf(size)).display())
  }

  private fun tag(version: Int): ByteArray {
    fun frame(
      id: String,
      data: ByteArray,
    ) = id.encodeToByteArray() + byteArrayOf(0, 0, 0, data.size.toByte(), 0, 0) + data
    val text = "[00:01.25]中文"
    val lyrics = if (version == 3) {
      "\u0001und\u0000\u0000".encodeToByteArray() + text.toByteArray(Charsets.UTF_16)
    } else {
      "\u0003und\u0000$text".encodeToByteArray()
    }
    val picture = "\u0000image/jpeg\u0000\u0003\u0000".encodeToByteArray() + byteArrayOf(1, 2)
    val body = frame("APIC", picture) + frame("USLT", lyrics)
    return "ID3".encodeToByteArray() + byteArrayOf(version.toByte(), 0, 0, 0, 0, 0, body.size.toByte()) + body
  }
}
