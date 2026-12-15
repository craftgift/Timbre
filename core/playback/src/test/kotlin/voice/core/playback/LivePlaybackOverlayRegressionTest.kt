package voice.core.playback

import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.playback.session.search.book
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A chapter refresh may hand back a list that no longer contains the chapter the
 * player is still on (radio sources return a brand new list each time). Overlaying
 * that stale chapter used to trip BookContent's invariant and crash the screen.
 */
class LivePlaybackOverlayRegressionTest {

  private fun chapter(name: String): Chapter =
    Chapter(ChapterId("online://play?c=$name"), name, 30_000, Instant.EPOCH, 0, emptyList())

  private val saved = book(chapters = listOf("c1", "c2").map(::chapter))

  @Test
  fun `a chapter replaced by a refresh keeps the persisted position`() {
    val live = LivePlaybackState(saved.id, ChapterId("online://play?c=gone"), 9_000, true, 1f)

    val overlaid = saved.overlay(live)

    assertEquals(saved.content.currentChapter, overlaid.content.currentChapter)
    assertEquals(saved.content.positionInChapter, overlaid.content.positionInChapter)
  }

  @Test
  fun `a chapter still present in the list is overlaid as before`() {
    val live = LivePlaybackState(saved.id, saved.chapters.last().id, 9_000, true, 1.5f)

    val overlaid = saved.overlay(live)

    assertEquals(saved.chapters.last().id, overlaid.content.currentChapter)
    assertEquals(9_000L, overlaid.content.positionInChapter)
    assertEquals(1.5f, overlaid.content.playbackSpeed)
  }
}
