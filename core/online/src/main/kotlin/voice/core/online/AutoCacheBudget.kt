package voice.core.online

/**
 * Pure eviction math of the prefetch budget: which auto cached chapters have
 * to go so the rest fits [budgetBytes]. Kept free of files so the order and
 * the protection rule are testable without downloading hundreds of megabytes.
 */
internal object AutoCacheBudget {

  /**
   * The entries to drop, oldest first, once the cache exceeds [budgetBytes].
   * Half of the cached bytes are freed in one pass so the next downloads do
   * not trigger another eviction right away, and the eviction still continues
   * until the cache fits [budgetBytes] even when it was far over the limit
   * (for example after the user lowered the limit). The chapter in [keep] is
   * never dropped: it was just stored, and dropping it would throw the
   * transfer away. When [keep] alone is larger than the budget the caller has
   * to drop it itself - this function cannot, so it returns the others only.
   */
  fun evictions(
    entries: List<OnlineAutoCacheIndex.Entry>,
    budgetBytes: Long,
    keep: OnlineChapterRef?,
  ): List<OnlineAutoCacheIndex.Entry> {
    val total = entries.sumOf { it.bytes }
    if (total <= budgetBytes) return emptyList()
    val targetBytes = minOf(total / 2, budgetBytes)
    var remaining = total
    val victims = ArrayList<OnlineAutoCacheIndex.Entry>()
    for (entry in entries.sortedBy { it.cachedAtMs }) {
      if (remaining <= targetBytes) break
      if (keep != null && entry.matches(keep)) continue
      victims.add(entry)
      remaining -= entry.bytes
    }
    return victims
  }

  private fun OnlineAutoCacheIndex.Entry.matches(ref: OnlineChapterRef): Boolean {
    return source == ref.source && bookId == ref.bookId && chapterId == ref.chapterId
  }
}
