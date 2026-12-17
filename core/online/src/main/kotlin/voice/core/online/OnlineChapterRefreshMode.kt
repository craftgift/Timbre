package voice.core.online

/** How an explicit chapter refresh treats the already stored chapter list. */
public enum class OnlineChapterRefreshMode {
  /** Keep a paged source's saved window and position; only append-style semantics apply. */
  Preserve,

  /**
   * Replace a paged source's saved window with the newly fetched first page
   * and reset its paging cursor. Intended for dynamic lists (daily picks,
   * charts, playlists). Non-paged sources always replace their full list.
   */
  Replace,
}
