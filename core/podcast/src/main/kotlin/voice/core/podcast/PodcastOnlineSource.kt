package voice.core.podcast

import android.app.Application
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import voice.core.online.ExtensionOnlineSource
import voice.core.online.OnlineChapter
import voice.core.online.OnlineRecommendGroup
import voice.core.online.OnlineSearchResult
import voice.core.online.OnlineSourceInfo
import voice.core.online.OnlineSubtitleCue
import voice.core.online.ResolvedStream
import voice.core.online.SubtitleTextParser
import voice.core.strings.R as StringsR

@Inject
@SingleIn(AppScope::class)
public class PodcastOnlineSource internal constructor(
  private val application: Application,
  private val repositoryProvider: Lazy<PodcastRepository>,
) : ExtensionOnlineSource {

  private val repository: PodcastRepository
    get() = repositoryProvider.value

  override fun handles(source: String): Boolean = source == PODCAST_SOURCE

  override suspend fun hasEnabledSources(): Boolean = repository.hasEnabledFeeds()

  override suspend fun isSourceAvailable(source: String): Boolean = source == PODCAST_SOURCE

  override suspend fun enabledSourceInfos(): List<OnlineSourceInfo> {
    if (!repository.hasEnabledFeeds()) return emptyList()
    return listOf(
      OnlineSourceInfo(
        name = PODCAST_SOURCE,
        displayName = application.getString(StringsR.string.podcast_source_chip_label),
        enabled = true,
      ),
    )
  }

  /**
   * One slot per subscription folder, plus the uncategorised one.
   *
   * A single flat slot put every show in one long list; grouping by the folders
   * the user already made keeps the discover page readable and matches the tabs
   * on the podcast screen.
   */
  override suspend fun recommendGroups(): List<OnlineRecommendGroup> {
    if (!repository.hasEnabledFeeds()) return emptyList()
    val sourceName = application.getString(StringsR.string.podcast_source_chip_label)
    val uncategorisedName = application.getString(StringsR.string.podcast_folder_uncategorised)
    val folders = repository.folders()
    return buildList {
      // Keep empty folders too: they are destinations the user created, and
      // hiding them here would make the discover tabs disagree with the
      // subscription screen's folder chips.
      add(
        OnlineRecommendGroup(
          source = PODCAST_SOURCE,
          sourceName = sourceName,
          groupId = UNCATEGORISED_GROUP_ID,
          name = uncategorisedName,
          pageSize = -1,
        ),
      )
      folders.folders.forEach { folder ->
        add(
          OnlineRecommendGroup(
            source = PODCAST_SOURCE,
            sourceName = sourceName,
            groupId = folderGroupId(folder.id),
            name = folder.name,
            pageSize = -1,
          ),
        )
      }
    }
  }

  override suspend fun browse(
    source: String,
    groupId: String,
    page: Int,
  ): List<OnlineSearchResult> {
    if (source != PODCAST_SOURCE || page != 1) return emptyList()
    val folders = repository.folders()
    val liveFolderIds = folders.folders.mapTo(HashSet()) { it.id }
    val enabled = repository.feeds().filter { it.enabled }
    val selected = when (groupId) {
      UNCATEGORISED_GROUP_ID -> {
        enabled.filter { feed ->
          val folderId = folders.feedFolders[feed.feedId]
          folderId == null || folderId !in liveFolderIds
        }
      }
      else -> {
        val folderId = folders.folders.firstOrNull { folderGroupId(it.id) == groupId }?.id
          ?: return emptyList()
        enabled.filter { folders.feedFolders[it.feedId] == folderId }
      }
    }
    return selected.map { it.toSearchResult() }
  }

  override suspend fun search(
    source: String,
    keyword: String,
  ): List<OnlineSearchResult> {
    if (source != PODCAST_SOURCE) return emptyList()
    val localMatches = repository.searchSubscribed(keyword).map { it.toSearchResult() }
    val remoteMatches = try {
      repository.searchDirectory(keyword).map { item ->
        OnlineSearchResult(
          source = PODCAST_SOURCE,
          bookId = item.feedId,
          title = item.title,
          author = item.author,
          cover = item.coverUrl,
          intro = item.genre,
          trackCount = item.trackCount,
        )
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (localMatches.isNotEmpty()) emptyList() else throw e
    }
    return (localMatches + remoteMatches).distinctBy { it.bookId }
  }

  override suspend fun chapters(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    if (source != PODCAST_SOURCE) return emptyList()
    return repository.fetchOrLoadChapters(bookId, forceRefresh = false)
  }

  override suspend fun refreshChapters(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    if (source != PODCAST_SOURCE) return emptyList()
    return repository.fetchOrLoadChapters(bookId, forceRefresh = true)
  }

  override suspend fun resolveDirectUrl(
    source: String,
    bookId: String,
    chapterId: String,
    order: Int?,
  ): ResolvedStream? {
    if (source != PODCAST_SOURCE) return null
    return repository.resolveEpisodeStream(bookId, chapterId)
  }

  /**
   * Subtitles come from the podcast namespace `<podcast:transcript>` tag,
   * parsed by [RssFeedParser] into [PodcastEpisode.transcriptUrl]. Feeds
   * without the tag simply report "not supported", which keeps the playback
   * screen's subtitle entry hidden.
   */
  override suspend fun subtitlesSupported(
    source: String,
    bookId: String,
  ): Boolean {
    if (source != PODCAST_SOURCE) return false
    return repository.hasEpisodeTranscripts(bookId)
  }

  override suspend fun subtitles(
    source: String,
    bookId: String,
    chapterId: String,
  ): List<OnlineSubtitleCue> {
    if (source != PODCAST_SOURCE) return emptyList()
    val text = repository.episodeTranscript(bookId, chapterId) ?: return emptyList()
    return SubtitleTextParser.withFilledGaps(SubtitleTextParser.parse(text))
  }

  /**
   * Podcasts are the only source that stores two episode orders, so the sort
   * toggle is offered for them and for nothing else.
   */
  override suspend fun supportsChapterSort(bookId: String): Boolean {
    return repository.feed(bookId) != null
  }

  override suspend fun supportsDiscoverGroupOrdering(source: String): Boolean = source == PODCAST_SOURCE

  override suspend fun chapterSortNewestFirst(bookId: String): Boolean? {
    return repository.feed(bookId)?.sortNewestFirst
  }

  override suspend fun setChapterSortNewestFirst(
    bookId: String,
    newestFirst: Boolean,
  ): Boolean {
    repository.setSortNewestFirst(bookId, newestFirst)
    return newestFirst
  }

  private fun PodcastFeed.toSearchResult(): OnlineSearchResult = OnlineSearchResult(
    source = PODCAST_SOURCE,
    bookId = feedId,
    title = title,
    author = author,
    cover = coverUrl,
    intro = description,
    trackCount = episodeCount,
  )

  private companion object {
    private const val UNCATEGORISED_GROUP_ID = "uncategorised"

    /** Stable slot id per folder, so the discover page can cache and reorder it. */
    private fun folderGroupId(folderId: String): String = "folder:$folderId"
  }
}
