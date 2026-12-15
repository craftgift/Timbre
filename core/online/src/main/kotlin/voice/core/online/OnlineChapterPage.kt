package voice.core.online

/** A bounded chapter batch. A null cursor means the source has ended. */
public data class OnlineChapterPage(
  public val items: List<OnlineChapter>,
  public val nextCursor: String? = null,
  /** Recommendation streams append fresh IDs even when their batch order restarts. */
  public val isStream: Boolean = false,
)
