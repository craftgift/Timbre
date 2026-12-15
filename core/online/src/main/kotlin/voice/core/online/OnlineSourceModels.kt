package voice.core.online

import kotlinx.serialization.Serializable

/** One source (interface) exposed by the download site: /api/interfaces. */
@Serializable
public data class OnlineSourceInfo(
  val name: String = "",
  val displayName: String = "",
  val enabled: Boolean = true,
)

/** Unified search result across all sources. */
@Serializable
public data class OnlineSearchResult(
  /** Which source this result came from: the interface name (A, B, ...). */
  val source: String = "",
  /** Source specific book id. Only meaningful together with [source]. */
  val bookId: String = "",
  val title: String = "",
  val author: String = "",
  val cover: String = "",
  val intro: String = "",
  val trackCount: Int = 0,
)

/** Unified chapter of an online book. */
@Serializable
public data class OnlineChapter(
  /** Source specific chapter id. */
  val id: String = "",
  val title: String = "",
  val durationSeconds: Int = 0,
  val order: Int = 0,
  val artist: String = "",
  val cover: String = "",
)

/**
 * The newest playback position kept in memory by the catalog, ahead of the
 * throttled persistence. Read by surfaces that poll (the home screen widget).
 */
public data class OnlineLivePosition(
  val chapterId: String,
  val positionMs: Long,
)

/** Books per page the host asks for when a slot does not declare a size. */
public const val DEFAULT_DISCOVER_PAGE_SIZE: Int = 30

/** One recommendation slot rendered on the discover page. */
@Serializable
public data class OnlineRecommendGroup(
  /** Source that owns this slot and also handles chapters/audio. */
  val source: String = "",
  val sourceName: String = "",
  val sourceDescription: String = "",
  val groupId: String = "",
  val name: String = "",
  val description: String = "",
  /** Cache lifetime declared by the source; 0 means "always refetch". */
  val cacheMinutes: Int = 0,
  /**
   * Books per page this slot serves; 0 = host default (30), a positive value
   * is the declared page size, -1 = unknown (probe until an empty page).
   */
  val pageSize: Int = 0,
)
