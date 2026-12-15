package voice.core.online

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleTextParserTest {

  @Test
  fun `parses webvtt with cue ids and notes`() {
    val vtt = """
      WEBVTT
      NOTE this is a comment
      
      intro
      00:00:01.000 --> 00:00:03.500
      Hello world
      
      00:00:04.000 --> 00:00:06.000
      Second line
      second row
    """.trimIndent()

    val cues = SubtitleTextParser.parse(vtt)

    assertEquals(
      listOf(
        OnlineSubtitleCue(startMs = 1_000, endMs = 3_500, text = "Hello world"),
        OnlineSubtitleCue(startMs = 4_000, endMs = 6_000, text = "Second line\nsecond row"),
      ),
      cues,
    )
  }

  @Test
  fun `parses webvtt timestamps without hours and across the hour boundary`() {
    val vtt = """
      WEBVTT

      00:01.000 --> 00:03.500
      Intro

      59:59.750 --> 01:00:01.250
      Next hour
    """.trimIndent()

    assertEquals(
      listOf(
        OnlineSubtitleCue(1_000, 3_500, "Intro"),
        OnlineSubtitleCue(3_599_750, 3_601_250, "Next hour"),
      ),
      SubtitleTextParser.parse(vtt),
    )
  }

  @Test
  fun `parses srt with comma fractions`() {
    val srt = """
      1
      00:00:02,250 --> 00:00:04,750
      你好
      
      2
      00:00:05,000 --> 00:00:07,000
      世界
    """.trimIndent()

    val cues = SubtitleTextParser.parse(srt)

    assertEquals(
      listOf(
        OnlineSubtitleCue(startMs = 2_250, endMs = 4_750, text = "你好"),
        OnlineSubtitleCue(startMs = 5_000, endMs = 7_000, text = "世界"),
      ),
      cues,
    )
  }

  @Test
  fun `returns empty for non subtitle text`() {
    assertEquals(emptyList<OnlineSubtitleCue>(), SubtitleTextParser.parse("plain episode notes"))
  }

  @Test
  fun `fills gaps with the next cue start`() {
    val cues = listOf(
      OnlineSubtitleCue(0, 1_000, "a"),
      OnlineSubtitleCue(3_000, 4_000, "b"),
      OnlineSubtitleCue(5_000, 5_000, "c"),
    )

    val filled = SubtitleTextParser.withFilledGaps(cues)

    assertEquals(3_000, filled[0].endMs)
    assertEquals(5_000, filled[1].endMs)
    // the last cue keeps its own end: there is no next start to borrow
    assertEquals(5_000, filled[2].endMs)
  }
}
