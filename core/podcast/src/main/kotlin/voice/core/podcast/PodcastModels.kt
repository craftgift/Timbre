package voice.core.podcast

import kotlinx.serialization.Serializable

public const val PODCAST_SOURCE: String = "RSS"

@Serializable
public data class PodcastFeed(
  public val feedId: String,
  public val feedUrl: String,
  public val title: String,
  public val author: String = "",
  public val description: String = "",
  public val coverUrl: String = "",
  public val link: String = "",
  public val language: String = "",
  public val enabled: Boolean = true,
  public val sortNewestFirst: Boolean = true,
  public val addedAt: Long = 0L,
  public val lastUpdatedAt: Long = 0L,
  public val episodeCount: Int = 0,
)

@Serializable
public data class PodcastEpisode(
  public val id: String,
  public val guid: String = "",
  public val title: String,
  public val description: String = "",
  public val audioUrl: String,
  public val mimeType: String = "",
  public val fileSizeBytes: Long = 0L,
  public val pubDateText: String = "",
  public val pubDateMillis: Long = 0L,
  public val durationSeconds: Int = 0,
  public val imageUrl: String = "",
  public val link: String = "",
  public val author: String = "",
  public val order: Int = 0,
  /** Transcript file of the podcast namespace `<podcast:transcript>` tag, if any. */
  public val transcriptUrl: String = "",
)

public data class ParsedPodcastFeed(
  public val feed: PodcastFeed,
  public val episodes: List<PodcastEpisode>,
)

@Serializable
public data class PodcastSearchItem(
  public val title: String,
  public val author: String = "",
  public val feedUrl: String,
  public val coverUrl: String = "",
  public val genre: String = "",
  public val trackCount: Int = 0,
) {
  public val feedId: String
    get() = PodcastIds.feedIdForUrl(feedUrl)
}

public data class OpmlOutline(
  public val title: String,
  public val feedUrl: String,
  public val htmlUrl: String = "",
)

public data class OpmlImportResult(
  public val total: Int,
  public val imported: Int,
  public val skipped: Int,
  public val failed: Int,
)

public class PodcastException public constructor(
  message: String,
  cause: Throwable? = null,
) : Exception(message, cause)
