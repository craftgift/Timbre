package voice.core.online

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AutoCacheBudgetTest {

  private fun entry(
    chapterId: String,
    bytes: Long,
    cachedAtMs: Long,
  ) = OnlineAutoCacheIndex.Entry(
    source = "A",
    bookId = "b1",
    chapterId = chapterId,
    bytes = bytes,
    cachedAtMs = cachedAtMs,
  )

  @Test
  fun `nothing is dropped while the budget fits`() {
    val entries = listOf(entry("c1", 100L, 1L), entry("c2", 100L, 2L))

    assertTrue(AutoCacheBudget.evictions(entries, budgetBytes = 500L, keep = null).isEmpty())
  }

  @Test
  fun `drops the oldest half once the budget is exceeded`() {
    val entries = listOf(
      entry("c1", 400L, 1L),
      entry("c2", 400L, 2L),
      entry("c3", 400L, 3L),
    )

    val victims = AutoCacheBudget.evictions(entries, budgetBytes = 1_100L, keep = null)

    assertEquals(listOf("c1", "c2"), victims.map { it.chapterId })
  }

  @Test
  fun `drops more than half when half would still exceed the budget`() {
    val entries = (1..5).map { index -> entry("c$index", 400L, index.toLong()) }

    val victims = AutoCacheBudget.evictions(entries, budgetBytes = 500L, keep = null)

    assertEquals(listOf("c1", "c2", "c3", "c4"), victims.map { it.chapterId })
    assertEquals(400L, 2_000L - victims.sumOf { it.bytes })
  }

  @Test
  fun `never drops the chapter that was just stored`() {
    // c1 is the oldest, but it is the one the prefetch just wrote
    val entries = listOf(
      entry("c1", 400L, 1L),
      entry("c2", 400L, 2L),
      entry("c3", 400L, 3L),
    )

    val victims = AutoCacheBudget.evictions(entries, budgetBytes = 500L, keep = OnlineChapterRef("A", "b1", "c1"))

    assertEquals(listOf("c2", "c3"), victims.map { it.chapterId })
  }

  @Test
  fun `a single chapter larger than the budget cannot be evicted into fitting`() {
    val entries = listOf(entry("c1", 900L, 1L))

    val victims = AutoCacheBudget.evictions(entries, budgetBytes = 500L, keep = OnlineChapterRef("A", "b1", "c1"))

    // the caller has to drop the kept chapter itself; this function may not
    assertTrue(victims.isEmpty())
  }
}
