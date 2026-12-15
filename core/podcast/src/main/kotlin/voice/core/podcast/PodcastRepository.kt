package voice.core.podcast

import android.app.Application
import android.net.Uri
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import voice.core.data.BookId
import voice.core.data.folders.ShelfFolderImporter
import voice.core.logging.api.Logger
import voice.core.online.OnlineBook
import voice.core.online.OnlineChapter
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineSourceService
import voice.core.online.OnlineUri
import voice.core.online.ResolvedStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

@Inject
@SingleIn(AppScope::class)
public class PodcastRepository internal constructor(
  private val application: Application,
  private val feedsStore: DataStore<List<PodcastFeed>>,
  private val episodeStore: PodcastEpisodeStore,
  private val httpClient: PodcastHttpClient,
  private val onlineSourceService: OnlineSourceService,
  private val onlinePlaybackCatalog: OnlinePlaybackCatalog,
  private val shelfFolderImporter: ShelfFolderImporter,
  private val folderStore: PodcastFolderStore,
) {

  private val mutationMutex = Mutex()
  private val recentRefreshCache = ConcurrentHashMap<String, Pair<Long, List<OnlineChapter>>>()
  private val pendingPreviewCache = object : LinkedHashMap<String, ParsedPodcastFeed>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ParsedPodcastFeed>): Boolean = size > 32
  }
  private val searchUrlStashes = object : LinkedHashMap<String, String>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>): Boolean = size > 128
  }

  public val feedsFlow: Flow<List<PodcastFeed>> = feedsStore.data

  /** The subscription folders and their memberships. */
  public val foldersFlow: Flow<PodcastFoldersState> = folderStore.state

  public val episodesMapFlow: StateFlow<Map<String, List<PodcastEpisode>>> = episodeStore.loadedEpisodes

  public val shelfFeedIdsFlow: Flow<Set<String>> = onlineSourceService.shelf().map { books ->
    books.asSequence()
      .filter { it.source == PODCAST_SOURCE }
      .mapTo(HashSet()) { it.bookId }
  }

  public suspend fun feeds(): List<PodcastFeed> = feedsStore.data.first()

  public suspend fun feed(feedId: String): PodcastFeed? {
    return feedsStore.data.first().firstOrNull { it.feedId == feedId }
  }

  public suspend fun hasEnabledFeeds(): Boolean {
    return feedsStore.data.first().any { it.enabled }
  }

  public suspend fun episodes(feedId: String): List<PodcastEpisode> {
    return episodeStore.episodes(feedId)
  }

  public suspend fun warmEpisodes() {
    episodeStore.loadAll()
  }

  // ---- folders -----------------------------------------------------------

  public suspend fun folders(): PodcastFoldersState = folderStore.current()

  /** Creates a folder (or returns the id of the one with the same name). */
  public suspend fun createFolder(name: String): String = folderStore.create(name)

  /** Renames a folder; false when it is gone or the name belongs to another one. */
  public suspend fun renameFolder(
    folderId: String,
    name: String,
  ): Boolean = folderStore.rename(folderId, name)

  /** Deletes folders; their feeds stay subscribed and become uncategorised. */
  public suspend fun deleteFolders(folderIds: Collection<String>): Int = folderStore.delete(folderIds)

  /** Moves feeds into [folderId], or out of every folder when it is null. */
  public suspend fun moveFeedsToFolder(
    feedIds: Collection<String>,
    folderId: String?,
  ): Boolean = folderStore.moveFeeds(feedIds, folderId)

  /** Drops memberships whose feed is no longer subscribed. */
  public suspend fun pruneFolders() {
    runFolderWrite("prune folder memberships") {
      folderStore.prune(feeds().mapTo(HashSet()) { it.feedId })
    }
  }

  public suspend fun searchDirectory(keyword: String): List<PodcastSearchItem> {
    val results = httpClient.searchDirectory(keyword)
    synchronized(searchUrlStashes) {
      results.forEach { item ->
        searchUrlStashes[item.feedId] = item.feedUrl
      }
    }
    return results
  }

  public suspend fun searchSubscribed(keyword: String): List<PodcastFeed> {
    val q = keyword.trim().lowercase()
    if (q.isEmpty()) return feeds()
    return feeds().filter { feed ->
      if (!feed.enabled) return@filter false
      if (feed.title.lowercase().contains(q) ||
        feed.author.lowercase().contains(q) ||
        feed.description.lowercase().contains(q)
      ) {
        return@filter true
      }
      episodeStore.episodes(feed.feedId).any { ep ->
        ep.title.lowercase().contains(q) || ep.description.lowercase().contains(q)
      }
    }
  }

  public fun stashedUrlFor(feedId: String): String? {
    return synchronized(searchUrlStashes) { searchUrlStashes[feedId] }
  }

  public suspend fun previewFeed(url: String): ParsedPodcastFeed {
    val normalized = PodcastIds.normalizeFeedUrl(url)
    val xml = httpClient.fetchXml(normalized)
    val parsed = withContext(Dispatchers.Default) {
      val raw = RssFeedParser.parseFeed(normalized, xml)
      val ordered = orderEpisodes(raw.episodes, raw.feed.sortNewestFirst)
      ParsedPodcastFeed(raw.feed.copy(episodeCount = ordered.size), ordered)
    }
    synchronized(pendingPreviewCache) {
      pendingPreviewCache[parsed.feed.feedId] = parsed
    }
    return parsed
  }

  public suspend fun subscribeUrl(
    url: String,
    addToShelf: Boolean = false,
    folderId: String? = null,
  ): ParsedPodcastFeed {
    val normalized = PodcastIds.normalizeFeedUrl(url)
    val xml = httpClient.fetchXml(normalized)
    val parsed = withContext(Dispatchers.Default) {
      RssFeedParser.parseFeed(normalized, xml)
    }
    val saved = persistSubscribedFeed(parsed, addToShelf)
    if (folderId != null) {
      // a failed folder write must not fail the subscription itself
      runFolderWrite("place ${saved.feed.feedId} into $folderId") {
        val _ = folderStore.moveFeeds(listOf(saved.feed.feedId), folderId)
      }
    }
    return saved
  }

  /**
   * Subscribes to a url that may point at a single feed *or* at an aggregated
   * OPML list, which is what most curated "awesome RSS" repositories publish.
   *
   * The import field is the one place a user pastes such a link, so it cannot
   * assume a single show: an OPML document is imported outline by outline.
   * [folderId] files every imported feed under that folder; null leaves them
   * uncategorised.
   */
  public suspend fun importFromUrl(
    url: String,
    addToShelf: Boolean = false,
    folderId: String? = null,
  ): ImportFromFileResult {
    val normalized = PodcastIds.normalizeFeedUrl(url)
    val xml = httpClient.fetchXml(normalized)
    if (!looksLikeOpml(xml)) {
      val parsed = withContext(Dispatchers.Default) {
        RssFeedParser.parseFeed(normalized, xml)
      }
      val saved = persistSubscribedFeed(parsed, addToShelf)
      if (folderId != null) {
        runFolderWrite("place ${saved.feed.feedId} into $folderId") {
          val _ = folderStore.moveFeeds(listOf(saved.feed.feedId), folderId)
        }
      }
      return ImportFromFileResult.SingleFeed(saved)
    }
    return importOpml(xml, addToShelf, folderId)
  }

  public suspend fun importFromUri(
    uri: Uri,
    addToShelf: Boolean = false,
    folderId: String? = null,
  ): ImportFromFileResult {
    val xml = withContext(Dispatchers.IO) {
      application.contentResolver.openInputStream(uri)?.use { input ->
        // Bounded read: readBytes() would materialize the whole file before the
        // size check ran, so a huge picker selection could OOM the app instead
        // of being rejected.
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0
        while (true) {
          val read = input.read(chunk)
          if (read < 0) break
          total += read
          if (total > MAX_IMPORT_BYTES) {
            throw PodcastException("文件过大，超过 16MB 上限")
          }
          out.write(chunk, 0, read)
        }
        out.toByteArray().toString(Charsets.UTF_8)
      } ?: throw PodcastException("无法读取所选文件")
    }
    if (looksLikeOpml(xml)) {
      return importOpml(xml, addToShelf, folderId)
    }
    val trimmed = xml.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    val fallbackUrl = "https://local.podcast/${uri.lastPathSegment.orEmpty().ifBlank { "feed.xml" }}"
    val parsed = withContext(Dispatchers.Default) {
      RssFeedParser.parseFeed(fallbackUrl, trimmed)
    }
    val saved = persistSubscribedFeed(parsed, addToShelf = addToShelf)
    if (folderId != null) {
      runFolderWrite("place ${saved.feed.feedId} into $folderId") {
        val _ = folderStore.moveFeeds(listOf(saved.feed.feedId), folderId)
      }
    }
    return ImportFromFileResult.SingleFeed(saved)
  }

  /**
   * True when [xml] is an OPML document. Checked on the root element rather than
   * by `contains("<opml")`: a show note quoting the tag would otherwise turn a
   * real feed into a "no usable subscription link" failure.
   */
  private fun looksLikeOpml(xml: String): Boolean {
    val head = xml.trimStart('\uFEFF', ' ', '\t', '\r', '\n').take(OPML_SNIFF_BYTES)
    return OPML_ROOT_REGEX.containsMatchIn(head)
  }

  private suspend fun importOpml(
    xml: String,
    addToShelf: Boolean,
    folderId: String?,
  ): ImportFromFileResult.Opml {
    val outlines = withContext(Dispatchers.Default) {
      RssFeedParser.parseOpml(xml)
    }
    if (outlines.isEmpty()) {
      throw PodcastException("OPML 文件中没有可用的播客订阅链接")
    }
    val existingIds = feeds().mapTo(HashSet()) { it.feedId }
    val importedIds = mutableListOf<String>()
    var imported = 0
    var skipped = 0
    var failed = 0
    for (outline in outlines) {
      val id = PodcastIds.feedIdForUrl(outline.feedUrl)
      if (id in existingIds) {
        skipped++
        continue
      }
      try {
        val _ = subscribeUrl(outline.feedUrl, addToShelf = addToShelf)
        existingIds += id
        importedIds += id
        imported++
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Failed to import OPML feed ${outline.feedUrl}")
        failed++
      }
    }
    // One write for the whole run: filing a 300 feed list one by one would
    // rewrite the folder file 300 times while the list is already on screen.
    if (folderId != null && importedIds.isNotEmpty()) {
      runFolderWrite("file ${importedIds.size} imported feeds into $folderId") {
        val _ = folderStore.moveFeeds(importedIds, folderId)
      }
    }
    return ImportFromFileResult.Opml(
      OpmlImportResult(total = outlines.size, imported = imported, skipped = skipped, failed = failed),
    )
  }

  private suspend fun persistSubscribedFeed(
    parsed: ParsedPodcastFeed,
    addToShelf: Boolean,
  ): ParsedPodcastFeed {
    val existing = mutationMutex.withLock {
      val currentFeeds = feedsStore.data.first()
      val prev = currentFeeds.firstOrNull { it.feedId == parsed.feed.feedId }
      val sortNewest = prev?.sortNewestFirst ?: parsed.feed.sortNewestFirst
      val ordered = withContext(Dispatchers.Default) {
        orderEpisodes(parsed.episodes, sortNewest)
      }
      val mergedFeed = parsed.feed.copy(
        enabled = prev?.enabled ?: true,
        sortNewestFirst = sortNewest,
        addedAt = prev?.addedAt?.takeIf { it > 0L } ?: parsed.feed.addedAt,
        lastUpdatedAt = System.currentTimeMillis(),
        episodeCount = ordered.size,
      )
      episodeStore.put(mergedFeed.feedId, ordered)
      feedsStore.updateData { list ->
        listOf(mergedFeed) + list.filterNot { it.feedId == mergedFeed.feedId }
      }
      mergedFeed to ordered
    }
    val (savedFeed, orderedEpisodes) = existing
    val onlineChapters = withContext(Dispatchers.Default) {
      orderedEpisodes.toOnlineChapters()
    }
    recentRefreshCache[savedFeed.feedId] = System.currentTimeMillis() to onlineChapters
    onlineSourceService.invalidateChapters(PODCAST_SOURCE, savedFeed.feedId)
    if (addToShelf) {
      addToShelfInternal(savedFeed, onlineChapters)
    } else if (onlineSourceService.shelfBook("${PODCAST_SOURCE}::${savedFeed.feedId}") != null) {
      val _ = onlinePlaybackCatalog.applyChapters(BookId(OnlineUri.buildBookUri(PODCAST_SOURCE, savedFeed.feedId)), onlineChapters)
    }
    return ParsedPodcastFeed(savedFeed, orderedEpisodes)
  }

  public suspend fun refreshFeed(feedId: String): ParsedPodcastFeed {
    val result = refreshFeedInternal(feedId)
    val onlineChapters = withContext(Dispatchers.Default) {
      result.episodes.toOnlineChapters()
    }
    if (onlineSourceService.shelfBook("${PODCAST_SOURCE}::$feedId") != null) {
      val _ = onlinePlaybackCatalog.applyChapters(BookId(OnlineUri.buildBookUri(PODCAST_SOURCE, feedId)), onlineChapters)
    }
    return result
  }

  /**
   * Fetches, parses and persists the feed without touching the playback catalog.
   *
   * The catalog drives its own refresh through [PodcastOnlineSource.refreshChapters]
   * and applies the returned list itself. Applying it here as well made the second
   * application diff the list against the copy the first one had just stored, so a
   * feed that had really gained an episode answered "already up to date".
   */
  internal suspend fun refreshFeedInternal(feedId: String): ParsedPodcastFeed {
    val existing = feed(feedId) ?: throw PodcastException("未找到该播客订阅")
    if (!PodcastIds.isSupportedHttpUrl(existing.feedUrl)) {
      throw PodcastException("本地导入的订阅源无法在线刷新")
    }
    val xml = httpClient.fetchXml(existing.feedUrl)
    val parsed = withContext(Dispatchers.Default) {
      RssFeedParser.parseFeed(existing.feedUrl, xml)
    }
    val result = mutationMutex.withLock {
      val currentFeed = feedsStore.data.first().firstOrNull { it.feedId == feedId }
        ?: throw PodcastException("订阅在刷新期间已被移除")
      val prev = currentFeed
      val ordered = withContext(Dispatchers.Default) {
        orderEpisodes(parsed.episodes, prev.sortNewestFirst)
      }
      val merged = parsed.feed.copy(
        feedId = prev.feedId,
        feedUrl = prev.feedUrl,
        enabled = prev.enabled,
        sortNewestFirst = prev.sortNewestFirst,
        addedAt = prev.addedAt,
        lastUpdatedAt = System.currentTimeMillis(),
        episodeCount = ordered.size,
      )
      episodeStore.put(feedId, ordered)
      feedsStore.updateData { current ->
        current.map { if (it.feedId == feedId) merged else it }
      }
      ParsedPodcastFeed(merged, ordered)
    }
    recentRefreshCache[feedId] = System.currentTimeMillis() to withContext(Dispatchers.Default) {
      result.episodes.toOnlineChapters()
    }
    onlineSourceService.invalidateChapters(PODCAST_SOURCE, feedId)
    return result
  }

  public suspend fun setFeedEnabled(
    feedId: String,
    enabled: Boolean,
  ) {
    mutationMutex.withLock {
      feedsStore.updateData { current ->
        current.map { if (it.feedId == feedId) it.copy(enabled = enabled) else it }
      }
    }
  }

  public suspend fun setSortNewestFirst(
    feedId: String,
    newestFirst: Boolean,
  ) {
    val updatedEpisodes = mutationMutex.withLock {
      val currentEpisodes = episodeStore.episodes(feedId)
      val reordered = withContext(Dispatchers.Default) {
        orderEpisodes(currentEpisodes, newestFirst)
      }
      episodeStore.put(feedId, reordered)
      feedsStore.updateData { list ->
        list.map {
          if (it.feedId == feedId) it.copy(sortNewestFirst = newestFirst) else it
        }
      }
      reordered
    }
    val chapters = withContext(Dispatchers.Default) {
      updatedEpisodes.toOnlineChapters()
    }
    recentRefreshCache[feedId] = System.currentTimeMillis() to chapters
    if (onlineSourceService.shelfBook("${PODCAST_SOURCE}::$feedId") != null) {
      val _ = onlinePlaybackCatalog.applyChapters(BookId(OnlineUri.buildBookUri(PODCAST_SOURCE, feedId)), chapters)
    }
  }

  public suspend fun addToShelf(feedId: String) {
    val feed = feed(feedId) ?: return
    val episodes = episodes(feedId).ifEmpty {
      if (PodcastIds.isSupportedHttpUrl(feed.feedUrl)) {
        refreshFeed(feedId).episodes
      } else {
        emptyList()
      }
    }
    if (episodes.isEmpty()) throw PodcastException("该播客暂无可播放的单集")
    addToShelfInternal(feed, episodes.toOnlineChapters())
  }

  public suspend fun removeFromShelf(feedId: String) {
    val bookId = BookId(OnlineUri.buildBookUri(PODCAST_SOURCE, feedId))
    shelfFolderImporter.forgetBooks(listOf(bookId))
    onlineSourceService.removeFromShelf("${PODCAST_SOURCE}::$feedId")
  }

  public suspend fun unsubscribe(
    feedId: String,
    removeFromShelf: Boolean = true,
  ) {
    if (removeFromShelf) {
      removeFromShelf(feedId)
    }
    mutationMutex.withLock {
      feedsStore.updateData { current -> current.filterNot { it.feedId == feedId } }
      episodeStore.remove(feedId)
    }
    // A feed id is derived from its url, so re-subscribing the same show reuses
    // the id: a leftover membership would drop it back into the folder it was
    // just removed from.
    runFolderWrite("forget the folder of $feedId") {
      folderStore.forgetFeeds(listOf(feedId))
    }
    recentRefreshCache.remove(feedId)
  }

  internal suspend fun fetchOrLoadChapters(
    bookId: String,
    forceRefresh: Boolean = false,
  ): List<OnlineChapter> {
    if (!forceRefresh) {
      recentRefreshCache[bookId]?.let { return it.second }
      val stored = episodeStore.episodes(bookId)
      if (stored.isNotEmpty()) {
        val chapters = withContext(Dispatchers.Default) {
          stored.toOnlineChapters()
        }
        recentRefreshCache[bookId] = System.currentTimeMillis() to chapters
        return chapters
      }
    }
    val existing = feed(bookId)
    if (existing != null) {
      return if (PodcastIds.isSupportedHttpUrl(existing.feedUrl)) {
        try {
          // forceRefresh comes from OnlinePlaybackCatalog.refreshChapters, which
          // applies the list this returns. The plain refreshFeed applies it too,
          // and the second application then saw no difference and reported
          // "already up to date" for a feed that had just gained an episode.
          val refreshed = if (forceRefresh) refreshFeedInternal(bookId) else refreshFeed(bookId)
          recentRefreshCache[bookId]?.second ?: withContext(Dispatchers.Default) {
            refreshed.episodes.toOnlineChapters()
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val stored = episodeStore.episodes(bookId)
          if (stored.isNotEmpty()) {
            withContext(Dispatchers.Default) { stored.toOnlineChapters() }
          } else {
            throw e
          }
        }
      } else {
        withContext(Dispatchers.Default) {
          episodeStore.episodes(bookId).toOnlineChapters()
        }
      }
    }
    if (!forceRefresh) {
      val cachedPreview = synchronized(pendingPreviewCache) { pendingPreviewCache[bookId] }
      if (cachedPreview != null) {
        return withContext(Dispatchers.Default) { cachedPreview.episodes.toOnlineChapters() }
      }
    }
    val stashedUrl = stashedUrlFor(bookId) ?: synchronized(pendingPreviewCache) {
      pendingPreviewCache[bookId]?.feed?.feedUrl
    }
    if (stashedUrl != null && PodcastIds.isSupportedHttpUrl(stashedUrl)) {
      val parsed = previewFeed(stashedUrl)
      return recentRefreshCache[bookId]?.second ?: withContext(Dispatchers.Default) {
        parsed.episodes.toOnlineChapters()
      }
    }
    return emptyList()
  }

  internal suspend fun resolveEpisodeStream(
    feedId: String,
    episodeId: String,
  ): ResolvedStream? {
    val stored = episodeStore.episodes(feedId)
    stored.firstOrNull { it.id == episodeId }?.let { ep ->
      return ResolvedStream(url = ep.audioUrl, headers = STREAM_HEADERS)
    }
    val feed = feed(feedId)
    if (feed != null && PodcastIds.isSupportedHttpUrl(feed.feedUrl)) {
      val refreshed = runCatching { refreshFeed(feedId) }.getOrNull()
      refreshed?.episodes?.firstOrNull { it.id == episodeId }?.let { ep ->
        return ResolvedStream(url = ep.audioUrl, headers = STREAM_HEADERS)
      }
    }
    val preview = synchronized(pendingPreviewCache) { pendingPreviewCache[feedId] }
    preview?.episodes?.firstOrNull { it.id == episodeId }?.let { ep ->
      return ResolvedStream(url = ep.audioUrl, headers = STREAM_HEADERS)
    }
    return null
  }

  /** Whether at least one stored episode of [feedId] ships a transcript file. */
  internal suspend fun hasEpisodeTranscripts(feedId: String): Boolean {
    return episodeStore.episodes(feedId).any { it.transcriptUrl.isNotBlank() }
  }

  /**
   * Downloads the transcript of [episodeId] and returns its raw text
   * (WebVTT or SRT). A missing episode, a missing transcript or a failed
   * download all degrade to null: the subtitle panel shows "no subtitles"
   * instead of an error.
   */
  internal suspend fun episodeTranscript(
    feedId: String,
    episodeId: String,
  ): String? {
    val episode = episodeStore.episodes(feedId).firstOrNull { it.id == episodeId }
    val url = episode?.transcriptUrl?.takeIf { PodcastIds.isSupportedHttpUrl(it) } ?: return null
    return try {
      httpClient.fetchXml(url)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      null
    }
  }

  internal suspend fun ensurePendingFeedSubscribed(book: OnlineBook) {
    if (book.source != PODCAST_SOURCE) return
    if (feed(book.bookId) != null) return
    val parsed = synchronized(pendingPreviewCache) { pendingPreviewCache[book.bookId] } ?: return
    mutationMutex.withLock {
      val current = feedsStore.data.first()
      if (current.any { it.feedId == book.bookId }) return@withLock
      val ordered = orderEpisodes(parsed.episodes, parsed.feed.sortNewestFirst)
      episodeStore.put(parsed.feed.feedId, ordered)
      feedsStore.updateData { list ->
        listOf(parsed.feed.copy(episodeCount = ordered.size)) + list
      }
    }
  }

  internal suspend fun restoreFromBackup(
    feeds: List<PodcastFeed>,
    episodesByFeedId: Map<String, List<PodcastEpisode>>,
  ): Int {
    var restoredCount = 0
    mutationMutex.withLock {
      val current = feedsStore.data.first().toMutableList()
      for (incoming in feeds) {
        if (incoming.feedId.isBlank() || incoming.feedUrl.isBlank()) continue
        val index = current.indexOfFirst { it.feedId == incoming.feedId }
        if (index >= 0) {
          current[index] = incoming
        } else {
          current += incoming
        }
        val incomingEpisodes = episodesByFeedId[incoming.feedId].orEmpty()
        if (incomingEpisodes.isNotEmpty() && episodeStore.episodes(incoming.feedId).isEmpty()) {
          episodeStore.put(incoming.feedId, incomingEpisodes)
        }
        restoredCount++
      }
      feedsStore.updateData { current }
    }
    return restoredCount
  }

  /**
   * Re-creates the folders of a backup and files the restored feeds into them.
   *
   * Folders are matched by name, not id: ids are random per install, so an id
   * from another device would point at nothing. A folder that already exists
   * with the same name is reused instead of duplicated.
   */
  internal suspend fun restoreFoldersFromBackup(
    folderNames: List<String>,
    restoredEntries: List<Pair<String, String?>>,
  ) {
    val validNames = folderNames.filter { isValidPodcastFolderName(it) }.distinct()
    if (validNames.isEmpty() && restoredEntries.none { it.second != null }) return
    val idsByName = validNames.associateWith { name -> folderStore.create(name) }
    val memberships = restoredEntries.mapNotNull { (feedId, folderName) ->
      val target = folderName?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
      // A folder missing from the saved list is still re-created by name, so a
      // feed does not silently fall back to "uncategorised" after a restore.
      val folderId = idsByName[target] ?: folderStore.create(target)
      feedId to folderId
    }
    if (memberships.isNotEmpty()) {
      for ((folderId, feedIds) in memberships.groupBy({ it.second }, { it.first })) {
        val _ = folderStore.moveFeeds(feedIds, folderId)
      }
    }
  }

  private suspend fun addToShelfInternal(
    feed: PodcastFeed,
    chapters: List<OnlineChapter>,
  ) {
    onlineSourceService.addToShelf(
      OnlineBook(
        source = PODCAST_SOURCE,
        bookId = feed.feedId,
        title = feed.title,
        author = feed.author,
        cover = feed.coverUrl,
        chapters = chapters,
      ),
    )
  }

  internal fun orderEpisodes(
    episodes: List<PodcastEpisode>,
    newestFirst: Boolean,
  ): List<PodcastEpisode> {
    val hasDates = episodes.count { it.pubDateMillis > 0L } >= (episodes.size / 2).coerceAtLeast(1)
    val sorted = if (hasDates) {
      if (newestFirst) {
        episodes.sortedWith(compareByDescending<PodcastEpisode> { it.pubDateMillis }.thenBy { it.order })
      } else {
        episodes.sortedWith(
          compareBy<PodcastEpisode> {
            if (it.pubDateMillis >
              0L
            ) {
              it.pubDateMillis
            } else {
              Long.MAX_VALUE
            }
          }.thenByDescending { it.order },
        )
      }
    } else {
      if (newestFirst) episodes else episodes.asReversed()
    }
    return sorted.mapIndexed { index, episode -> episode.copy(order = index + 1) }
  }

  private fun List<PodcastEpisode>.toOnlineChapters(): List<OnlineChapter> = mapIndexed { index, episode ->
    OnlineChapter(
      id = episode.id,
      title = episode.title,
      durationSeconds = episode.durationSeconds,
      order = if (episode.order > 0) episode.order else index + 1,
    )
  }

  public sealed interface ImportFromFileResult {
    public data class SingleFeed(public val parsed: ParsedPodcastFeed) : ImportFromFileResult
    public data class Opml(public val summary: OpmlImportResult) : ImportFromFileResult
  }

  private companion object {
    private const val MAX_IMPORT_BYTES = 16 * 1024 * 1024

    /** Only the document head is inspected; an OPML root is always within it. */
    private const val OPML_SNIFF_BYTES = 4 * 1024
    private val OPML_ROOT_REGEX = Regex("""(?is)<\s*opml[\s>/]""")

    private val STREAM_HEADERS = mapOf("User-Agent" to PodcastHttpClient.USER_AGENT)
  }
}
