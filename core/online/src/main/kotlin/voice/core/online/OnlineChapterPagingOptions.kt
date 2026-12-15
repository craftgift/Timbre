package voice.core.online

/** Source-specific batch size and automatic playback prefetch distance. */
public data class OnlineChapterPagingOptions(
  public val pageSize: Int = 30,
  public val prefetchDistance: Int = 5,
) {
  init {
    require(pageSize in 1..100)
    require(prefetchDistance in 0..100)
  }
}
