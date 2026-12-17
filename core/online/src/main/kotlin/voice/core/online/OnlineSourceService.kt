package voice.core.online

import android.os.SystemClock
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import voice.core.common.DispatcherProvider
import voice.core.logging.api.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Facade over [OnlineSourceClient] that owns the configuration stores and the
 * token lifecycle: the token is cached, and on expiry the card key login is
 * repeated silently (the captcha is solvable programmatically, see
 * [CaptchaExtractor]) so the user never sees a login flow.
 */
@SingleIn(AppScope::class)
public class OnlineSourceService @Inject internal constructor(
  @OnlineSourceEnabledStore private val enabledStore: DataStore<Boolean>,
  @OnlineSourceBaseUrlStore private val baseUrlStore: DataStore<String>,
  @OnlineSourceCredentialStore private val credentialStore: DataStore<String>,
  @OnlineSourceTokenStore private val tokenStore: DataStore<String>,
  @OnlineSourceBooksStore private val booksStore: DataStore<List<OnlineBook>>,
  private val chapterStore: OnlineChapterStore,
  private val coverStore: OnlineCoverStore,
  @OnlineSourceStreamingClient private val httpClient: OkHttpClient,
  private val client: OnlineSourceClient,
  dispatcherProvider: DispatcherProvider,
  private val extensionSources: Set<@JvmSuppressWildcards ExtensionOnlineSource>,
  @OnlineDiscoverSourceOrderStore private val discoverSourceOrderStore: DataStore<List<String>>,
  @OnlineDiscoverGroupOrderStore private val discoverGroupOrderStore: DataStore<List<String>>,
) {

  internal constructor(
    enabledStore: DataStore<Boolean>,
    baseUrlStore: DataStore<String>,
    credentialStore: DataStore<String>,
    tokenStore: DataStore<String>,
    booksStore: DataStore<List<OnlineBook>>,
    chapterStore: OnlineChapterStore,
    coverStore: OnlineCoverStore,
    httpClient: OkHttpClient,
    client: OnlineSourceClient,
    dispatcherProvider: DispatcherProvider,
    extensionSources: Set<@JvmSuppressWildcards ExtensionOnlineSource>,
  ) : this(
    enabledStore = enabledStore,
    baseUrlStore = baseUrlStore,
    credentialStore = credentialStore,
    tokenStore = tokenStore,
    booksStore = booksStore,
    chapterStore = chapterStore,
    coverStore = coverStore,
    httpClient = httpClient,
    client = client,
    dispatcherProvider = dispatcherProvider,
    extensionSources = extensionSources,
    discoverSourceOrderStore = EmptyStringListStore(),
    discoverGroupOrderStore = EmptyStringListStore(),
  )

  /** Background cover downloads. Writes go through the stores' own locks, so
   *  concurrent downloads for different books stay safe. */
  private val coverScope = CoroutineScope(SupervisorJob() + dispatcherProvider.io)

  /** The streaming client has no call timeout on purpose (a chapter stays
   *  open); a cover download must finish, so it gets its own deadline while
   *  sharing the connection pool. */
  private val coverHttpClient = httpClient.newBuilder()
    .callTimeout(15, TimeUnit.SECONDS)
    .build()
  private val loginMutex = Mutex()

  // Session owners register after construction, keeping their service dependency acyclic in DI.
  @JvmField
  @Volatile
  internal var playbackCatalog: OnlinePlaybackCatalog? = null

  @JvmField
  @Volatile
  internal var cacheManager: OnlineBookCacheManager? = null

  private var cachedToken: String? = null
  private val audioRateLimits = ConcurrentHashMap<String, AudioRateLimit>()
  private val chaptersCache = object : LinkedHashMap<String, List<OnlineChapter>>(0, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<OnlineChapter>>): Boolean {
      return size > 24
    }
  }
  private data class ChapterPagingSession(
    val page: Int,
    val cursor: String?,
    val chapters: List<OnlineChapter>,
  )
  private val chapterRequests = ChapterWindowRequests()
  private val chapterPagingSessions = object : LinkedHashMap<String, ChapterPagingSession>(0, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ChapterPagingSession>): Boolean = size > 24
  }

  /** Emits whether the online source is configured and switched on. */
  public val enabledFlow: Flow<Boolean> = enabledStore.data

  /** The list of search sources, only meaningful when enabled. */
  public suspend fun isConfigured(): Boolean {
    return isServerConfigured() || extensionSources.any { it.hasEnabledSources() }
  }

  private suspend fun isServerConfigured(): Boolean {
    return enabledStore.data.first() &&
      baseUrlStore.data.first().isNotBlank() &&
      credentialStore.data.first().isNotBlank()
  }

  internal suspend fun isSourceAvailable(source: String): Boolean {
    val backend = extensionBackendFor(source) ?: return !source.startsWith("jdr:") && isServerConfigured()
    return backend.isSourceAvailable(source)
  }

  private fun extensionBackendFor(source: String): ExtensionOnlineSource? {
    return extensionSources.firstOrNull { it.handles(source) }
  }

  internal fun captureTrack(
    ref: OnlineChapterRef,
    order: Int?,
  ): OnlineTrackSource {
    return extensionBackendFor(ref.source)?.captureTrack(ref.source, ref.bookId, ref.chapterId, order)
      ?: OnlineTrackSource(
        audio = { resolveDirectUrl(ref.source, ref.bookId, ref.chapterId, order) },
        subtitles = { subtitles(ref.source, ref.bookId, ref.chapterId) },
      )
  }

  /** User-configured display ordering of discover/online source IDs. */
  public fun discoverSourceOrder(): Flow<List<String>> = discoverSourceOrderStore.data

  /** Persists the user's preferred ordering of discover/online source IDs. */
  public suspend fun setDiscoverSourceOrder(order: List<String>) {
    val cleaned = order.asSequence()
      .map(String::trim)
      .filter(String::isNotEmpty)
      .distinct()
      .toList()
    discoverSourceOrderStore.updateData { cleaned }
  }

  public suspend fun sources(): List<OnlineSourceInfo> {
    // extension sources need no server: list them first, and never let a
    // server failure (or missing configuration) hide them
    val extensionInfos = extensionSources
      .filter { it.hasEnabledSources() }
      .flatMap { it.enabledSourceInfos() }
    val serverInfos = if (isServerConfigured()) {
      runCatching {
        val (base, _) = authed()
        withRelogin { client.interfaces(base, it) }
      }.getOrDefault(emptyList())
    } else {
      emptyList()
    }
    val order = discoverSourceOrderStore.data.first()
    return sortBySourceOrder(extensionInfos + serverInfos, order) { it.name }
  }

  /**
   * Searches one source. [source] is an interface name from [sources]
   * or a `jdr:` prefixed extension source.
   */
  public suspend fun search(
    source: String,
    keyword: String,
  ): List<OnlineSearchResult> {
    val backend = extensionBackendFor(source)
    if (backend != null) {
      return backend.search(source, keyword)
    }
    val (base, _) = authed()
    return withRelogin {
      client.searchSource(base, it, source, keyword)
    }
  }

  /**
   * Whether [source] offers subtitles for [bookId]. Only locally dispatched
   * backends can answer; the remote download server has no subtitle contract,
   * and a failing backend must degrade to "no subtitles" instead of breaking
   * the playback screen.
   */
  public suspend fun subtitlesSupported(
    source: String,
    bookId: String,
  ): Boolean {
    val backend = extensionBackendFor(source) ?: return false
    return try {
      backend.subtitlesSupported(source, bookId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      false
    }
  }

  /** Subtitle cues of one chapter; errors degrade to an empty list. */
  public suspend fun subtitles(
    source: String,
    bookId: String,
    chapterId: String,
  ): List<OnlineSubtitleCue> {
    val backend = extensionBackendFor(source) ?: return emptyList()
    return try {
      backend.subtitles(source, bookId, chapterId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      emptyList()
    }
  }

  /** Recommendation slots from locally installed .jdr packages.
   *  A broken backend must not hide the others. */
  public suspend fun recommendGroups(): List<OnlineRecommendGroup> {
    val groups = extensionSources
      .filter { it.hasEnabledSources() }
      .flatMap { backend ->
        try {
          backend.recommendGroups()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          emptyList()
        }
      }
    val order = discoverSourceOrderStore.data.first()
    val sourceOrdered = sortBySourceOrder(groups, order) { it.source }
    val groupOrder = discoverGroupOrderStore.data.first()
    val ordered = sourceOrdered.toMutableList()
    sourceOrdered.map { it.source }.distinct().forEach { source ->
      val prefix = "$source::"
      val slotOrder = groupOrder.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
      val slotRank = HashMap<String, Int>(slotOrder.size)
      slotOrder.forEachIndexed { index, id -> slotRank.putIfAbsent(id, index) }
      val indices = ordered.indices.filter { ordered[it].source == source }
      val sortedSlots = indices.map { ordered[it] }.sortedWith(
        compareBy<OnlineRecommendGroup> { slotRank[it.groupId] ?: Int.MAX_VALUE }.thenBy { ordered.indexOf(it) },
      )
      sortedSlots.forEachIndexed { index, group -> ordered[indices[index]] = group }
    }
    return ordered
  }

  /** Stable persisted key for a slot within its source. */
  public fun recommendGroupOrderKey(
    source: String,
    groupId: String,
  ): String = "$source::$groupId"

  /** All persisted slot-order changes, so an open discover page can refresh. */
  public fun discoverGroupOrderChanges(): Flow<List<String>> = discoverGroupOrderStore.data

  /** User-configured slot order for one source, e.g. podcast folders. */
  public fun discoverGroupOrder(source: String): Flow<List<String>> = discoverGroupOrderStore.data.map { stored ->
    val prefix = "$source::"
    stored.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
  }

  /** Persists slot order without changing any other source's slots. */
  public suspend fun setDiscoverGroupOrder(
    source: String,
    order: List<String>,
  ) {
    val prefix = "$source::"
    val cleaned = order.map(String::trim).filter(String::isNotEmpty).distinct().map { prefix + it }
    discoverGroupOrderStore.updateData { current ->
      current.filterNot { it.startsWith(prefix) } + cleaned
    }
  }

  /** Whether this source can reorder its own recommendation slots. */
  public suspend fun supportsDiscoverGroupOrdering(source: String): Boolean {
    return extensionBackendFor(source)?.supportsDiscoverGroupOrdering(source) ?: false
  }

  /** Drops a book's cached chapters after its source data changes elsewhere. */
  public fun invalidateChapters(
    source: String,
    bookId: String,
  ) {
    synchronized(chaptersCache) {
      chaptersCache.remove("$source::$bookId")
    }
    synchronized(chapterPagingSessions) {
      chapterRequests.invalidate("$source::$bookId")
      chapterPagingSessions.remove("$source::$bookId")
    }
    playbackCatalog?.invalidateChapters(source, bookId)
  }

  /** Loads books for one recommendation slot. Errors surface to the UI
   *  instead of being swallowed into an empty list. */
  public suspend fun browse(
    source: String,
    groupId: String,
    page: Int = 1,
  ): List<OnlineSearchResult> {
    val backend = extensionBackendFor(source) ?: return emptyList()
    return backend.browse(source, groupId, page)
  }

  public suspend fun chapters(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    if (supportsChapterPaging(source)) return initialChapterWindow(source, bookId)
    val cacheKey = "$source::$bookId"
    synchronized(chaptersCache) {
      chaptersCache[cacheKey]?.let { return it }
    }
    val chapters = fetchChapters(source, bookId)
    synchronized(chaptersCache) {
      chaptersCache[cacheKey] = chapters
    }
    return chapters
  }

  /**
   * Re-fetches the chapter list of a book from the source, bypassing the
   * in-memory cache, and stores the fresh list there. Used when the user
   * asks for new chapters of a book that is still being updated.
   */
  public suspend fun refreshChapters(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    if (supportsChapterPaging(source)) return initialChapterWindow(source, bookId)
    val backend = extensionBackendFor(source)
    val chapters = if (backend != null) {
      backend.refreshChapters(source, bookId)
    } else {
      fetchChapters(source, bookId)
    }
    synchronized(chaptersCache) {
      chaptersCache["$source::$bookId"] = chapters
    }
    return chapters
  }

  /**
   * Fetches page one of a paged source without consulting the in-memory
   * window, then replaces that window and its cursor with the fresh page.
   * Other sources fall back to [refreshChapters]. A failed fetch leaves the
   * previous window and cursor untouched.
   */
  public suspend fun reloadPagedChapterWindow(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    if (!supportsChapterPaging(source)) return refreshChapters(source, bookId)
    val key = "$source::$bookId"
    return chapterRequests.withLock(key) { isCurrent ->
      if (!isCurrent()) throw CancellationException("Chapter window invalidated")
      val options = extensionBackendFor(source)?.chapterPagingOptions(source) ?: OnlineChapterPagingOptions()
      val result = chapterPage(source, bookId, page = 1, size = options.pageSize, cursor = null)
      val chapters = result.items.distinctBy { it.id }
      if (chapters.isEmpty()) throw OnlineSourceException("the source returned no chapters; please retry")
      synchronized(chapterPagingSessions) {
        if (!isCurrent()) throw CancellationException("Chapter window invalidated")
        chapterPagingSessions[key] = ChapterPagingSession(1, result.nextCursor, chapters)
      }
      chapters
    }
  }

  public suspend fun supportsChapterPaging(source: String): Boolean = extensionBackendFor(source)?.supportsChapterPaging(source) == true

  public suspend fun chapterPage(
    source: String,
    bookId: String,
    page: Int = 1,
    size: Int = 30,
    cursor: String? = null,
  ): OnlineChapterPage {
    require(page > 0 && size in 1..100)
    val backend = extensionBackendFor(source)
    return if (backend?.supportsChapterPaging(source) == true) {
      backend.chapterPage(source, bookId, page, size, cursor)
    } else {
      OnlineChapterPage(chapters(source, bookId))
    }
  }

  private suspend fun initialChapterWindow(
    source: String,
    bookId: String,
  ): List<OnlineChapter> = chapterRequests.withLock("$source::$bookId") { isCurrent ->
    val key = "$source::$bookId"
    if (!isCurrent()) throw CancellationException("Chapter window invalidated")
    synchronized(chapterPagingSessions) { chapterPagingSessions[key] }?.let { return@withLock it.chapters }
    val options = extensionBackendFor(source)?.chapterPagingOptions(source) ?: OnlineChapterPagingOptions()
    val result = chapterPage(source, bookId, size = options.pageSize)
    val chapters = result.items.distinctBy { it.id }
    if (chapters.isEmpty()) throw OnlineSourceException("the source returned no chapters; please retry")
    synchronized(chapterPagingSessions) {
      if (!isCurrent()) throw CancellationException("Chapter window invalidated")
      chapterPagingSessions[key] = ChapterPagingSession(1, result.nextCursor, chapters)
    }
    chapters
  }

  /**
   * Loads at most one batch within the source's prefetch distance.
   * [force] allows a request at the actual tail even when prefetch is disabled.
   * Failures leave the cursor and current window intact.
   */
  public suspend fun extendChapterWindow(
    source: String,
    bookId: String,
    currentChapterId: String,
    knownChapters: List<OnlineChapter> = emptyList(),
    force: Boolean = false,
  ): List<OnlineChapter>? {
    val key = "$source::$bookId"
    return chapterRequests.withLock(key) { isCurrent ->
      if (!isCurrent() || !supportsChapterPaging(source)) return@withLock null
      val options = extensionBackendFor(source)?.chapterPagingOptions(source) ?: OnlineChapterPagingOptions()
      val session = synchronized(chapterPagingSessions) { chapterPagingSessions[key] }
      val known = session?.chapters?.takeIf { chapters -> chapters.any { it.id == currentChapterId } }
        ?: knownChapters
      val index = known.indexOfFirst { it.id == currentChapterId }
      if (index < 0) return@withLock null
      val remaining = known.lastIndex - index
      // Keep the current chapter, every loaded successor, and a full new batch in the bounded window.
      val prefetchDistance = minOf(options.prefetchDistance, 119 - options.pageSize)
      if (force) {
        if (remaining != 0) return@withLock null
      } else if (options.prefetchDistance == 0 || remaining > prefetchDistance) {
        return@withLock null
      }
      if (session != null && session.cursor == null) return@withLock null
      val page = (session?.page ?: 0) + 1
      val result = chapterPage(source, bookId, page, options.pageSize, session?.cursor)
      val tailOrder = known.lastOrNull()?.order ?: 0
      // A restored finite window may be ahead of the restarted paging cursor.
      val additions = if (result.isStream || tailOrder <= 0) result.items else result.items.filter { it.order > tailOrder }
      val merged = (known + additions).distinctBy { it.id }
      // Preserve the current chapter, even when restoring a window larger than the limit.
      val current = merged.indexOfFirst { it.id == currentChapterId }
      val start = (merged.size - 120).coerceAtLeast(0).coerceAtMost(current)
      val window = merged.drop(start).take(120)
      synchronized(chapterPagingSessions) {
        if (!isCurrent()) return@withLock null
        chapterPagingSessions[key] = ChapterPagingSession(page, result.nextCursor, window)
      }
      if (window == known) null else window
    }
  }

  private suspend fun fetchChapters(
    source: String,
    bookId: String,
  ): List<OnlineChapter> {
    val backend = extensionBackendFor(source)
    if (backend != null) {
      return backend.chapters(source, bookId)
    }
    val (base, _) = authed()
    return withRelogin {
      val response = client.sourceAlbumListResponse(base, it, source, bookId)
      if (!response.first) {
        throw OnlineSourceException(response.second ?: "the source returned no chapter list")
      }
      response.third
    }
  }

  /**
   * Whether [source] lets the user flip the chapter order of [bookId].
   *
   * Only backends that keep both orders answer true; the download server and
   * plain extension sources return false, so their dialogs show no toggle.
   */
  public suspend fun supportsChapterSort(
    source: String,
    bookId: String,
  ): Boolean {
    return extensionBackendFor(source)?.supportsChapterSort(bookId) ?: false
  }

  /** Current order of [bookId], or null when [source] cannot choose one. */
  public suspend fun chapterSortNewestFirst(
    source: String,
    bookId: String,
  ): Boolean? {
    return extensionBackendFor(source)?.chapterSortNewestFirst(bookId)
  }

  /**
   * Flips the stored order of [bookId] and drops the cached chapter list, so
   * the next read returns the reordered one instead of the stale copy.
   */
  public suspend fun setChapterSortNewestFirst(
    source: String,
    bookId: String,
    newestFirst: Boolean,
  ): Boolean {
    val backend = extensionBackendFor(source) ?: return newestFirst
    val applied = backend.setChapterSortNewestFirst(bookId, newestFirst)
    invalidateChapters(source, bookId)
    return applied
  }

  /** Drops all chapter caches when the configured server identity changes. */
  public fun invalidateAllChapters() {
    synchronized(chaptersCache) {
      chaptersCache.clear()
    }
    synchronized(chapterPagingSessions) {
      chapterRequests.invalidateAll()
      chapterPagingSessions.clear()
    }
    playbackCatalog?.invalidateAllChapters()
  }

  /**
   * Resolves a temporary direct streaming url (plus optional headers) for one chapter.
   *
   * [order] is the chapter's position in the album, forwarded to extension
   * sources only: their audio stage often accepts an episode number instead of
   * the chapter id, and the extras collected while listing chapters do not
   * survive a cold start. The built-in server resolves the number itself.
   */
  public suspend fun resolveDirectUrl(
    source: String,
    bookId: String,
    chapterId: String,
    order: Int? = null,
  ): ResolvedStream? {
    val backend = extensionBackendFor(source)
    if (backend != null) {
      return backend.resolveDirectUrl(source, bookId, chapterId, order)
    }
    val base = baseUrlStore.data.first()
    val rateLimitKey = "$base::$source"
    ensureAudioRateLimitElapsed(rateLimitKey)
    return try {
      withRelogin { client.sourceAudio(base, it, source, bookId, chapterId)?.let(::ResolvedStream) }
    } catch (e: OnlineSourceException) {
      if (e.httpStatusCode != HTTP_TOO_MANY_REQUESTS) throw e
      val cooldownMs = (e.retryAfterMs ?: DEFAULT_AUDIO_RATE_LIMIT_MS)
        .coerceIn(MIN_AUDIO_RATE_LIMIT_MS, MAX_AUDIO_RATE_LIMIT_MS)
      if (audioRateLimits.size >= MAX_AUDIO_RATE_LIMITS) audioRateLimits.clear()
      audioRateLimits[rateLimitKey] = AudioRateLimit(
        message = e.message,
        retryAtElapsedMs = SystemClock.elapsedRealtime() + cooldownMs,
      )
      throw e
    }
  }

  /** The books added from the online source, most recently added first. */
  public fun shelf(): Flow<List<OnlineBook>> {
    return booksStore.data
  }

  /**
   * Adds or updates an online book (upsert by [OnlineBook.key]). Re-adding a
   * book that is already on the shelf keeps its playback position, its skip
   * settings and the durations measured from real streams: only the chapter
   * list itself is taken from the fresh copy.
   *
   * The chapter list is persisted in [chapterStore], not in the shelf record:
   * the shelf JSON stays small and position saves do not rewrite the chapters.
   */
  public suspend fun addToShelf(book: OnlineBook) {
    if (book.chapters.isNotEmpty()) {
      // merged against the freshest stored list under the store lock; a disk
      // failure must not abort the shelf add - the chapters then simply stay
      // as they were and playback falls back to the source
      runCatching {
        chapterStore.update(book.key) { stored ->
          mergeChapterDurations(stored, book.chapters)
        }
      }.onFailure { Logger.w("Failed to store the chapter list of ${book.key}: $it") }
    }
    booksStore.updateData { current ->
      val existing = current.firstOrNull { it.key == book.key }
      // the url a cover was downloaded from outlives the file it produced:
      // keep it so a deleted file can be fetched again
      val coverUrl = book.cover.takeIf { it.startsWith("http") }
        ?: existing?.coverUrl
        ?: book.coverUrl
      val merged = if (existing == null) {
        book.copy(coverUrl = coverUrl)
      } else {
        book.copy(
          coverUrl = coverUrl,
          currentChapterId = existing.currentChapterId,
          positionMs = existing.positionMs,
          skipIntroMs = existing.skipIntroMs,
          skipOutroMs = existing.skipOutroMs,
          skipSilence = existing.skipSilence,
          playbackSpeed = existing.playbackSpeed,
          gain = existing.gain,
        )
      }
      // a fresh copy without chapters must not wipe the stored list: it would
      // break the offline playback of a book whose source forgot the chapters
      listOf(merged.copy(chapters = emptyList(), addedAt = System.currentTimeMillis())) +
        current.filterNot { it.key == book.key }
    }
    if (book.cover.startsWith("http")) {
      coverScope.launch {
        rewriteCoverToLocalFile(book.key, book.cover)
      }
    }
  }

  /**
   * Takes the chapter list from [fresh] but keeps a duration the shelf
   * already measured when the fresh entry reports none, so re-adding a book
   * does not throw away corrected durations.
   */
  private fun mergeChapterDurations(
    old: List<OnlineChapter>,
    fresh: List<OnlineChapter>,
  ): List<OnlineChapter> {
    if (old.isEmpty()) return fresh
    val oldById = old.associateBy { it.id }
    return fresh.map { chapter ->
      val previous = oldById[chapter.id]
      if (previous != null && chapter.durationSeconds <= 0 && previous.durationSeconds > 0) {
        chapter.copy(durationSeconds = previous.durationSeconds)
      } else {
        chapter
      }
    }
  }

  /**
   * The chapter list kept locally for [key], without touching the source.
   *
   * A backup carries the list the book had when it was saved: an online source
   * that has since grown from 300 to 500 episodes must not leak that growth
   * into a restored book.
   */
  public suspend fun storedChapters(key: String): List<OnlineChapter> {
    return chapterStore.chapters(key)
  }

  /**
   * Lays the chapter list a backup carried down for [key], replacing whatever
   * this device had cached. An empty list - an older backup without one - keeps
   * the local list instead of wiping it.
   */
  public suspend fun restoreStoredChapters(
    key: String,
    chapters: List<OnlineChapter>,
  ) {
    if (chapters.isEmpty()) return
    chapterStore.put(key, chapters)
  }

  /**
   * Upserts a shelf entry coming from a backup. Unlike [addToShelf], which is
   * meant for re-adds from a search result and keeps what the device already
   * has, this one writes the backed-up position and settings over the stored
   * ones. A book that is already on the shelf keeps its own title, cover and
   * added time - only the playback state comes from the backup.
   */
  public suspend fun restoreShelfEntry(book: OnlineBook) {
    val backupCover = usableCover(book.key, book.cover, book.coverUrl)
    updatePlaybackState {
      booksStore.updateData { current ->
        val existing = current.firstOrNull { it.key == book.key }
        val merged = if (existing == null) {
          book.copy(cover = backupCover, chapters = emptyList())
        } else {
          existing.copy(
            // the backup carries a cover of its own (a file it wrote, or the
            // remote url); keep the stored one only when the backup has none
            cover = backupCover.ifBlank { usableCover(book.key, existing.cover, existing.coverUrl) },
            coverUrl = book.coverUrl ?: existing.coverUrl,
            currentChapterId = book.currentChapterId,
            positionMs = book.positionMs,
            skipIntroMs = book.skipIntroMs,
            skipOutroMs = book.skipOutroMs,
            skipSilence = book.skipSilence,
            playbackSpeed = book.playbackSpeed,
            gain = book.gain,
          )
        }
        // insert where the added time belongs instead of at the front, so a
        // restore does not shuffle the shelf
        val without = current.filterNot { it.key == book.key }
        val index = without.indexOfFirst { it.addedAt <= merged.addedAt }
        without.toMutableList().apply { add(if (index < 0) size else index, merged) }
      }
      playbackCatalog?.resetSessionPosition(book.key)
    }
  }

  /**
   * A cover value that means something on this device: a remote url, or a
   * local file that is really there. A path recorded by another device - or
   * one whose file was deleted when the book left the shelf - is dropped in
   * favour of [url], so it neither renders blank nor travels into the next
   * backup again.
   */
  private suspend fun usableCover(
    key: String,
    cover: String,
    url: String? = null,
  ): String {
    if (cover.startsWith("http")) return cover
    if (cover.startsWith("file:") && coverStore.file(key) != null) return cover
    return url?.takeIf { it.startsWith("http") }.orEmpty()
  }

  /** Removes the shelf record and its local downloads; remote files stay untouched. */
  public suspend fun removeFromShelf(key: String) {
    val book = shelfBook(key) ?: return
    invalidateChapters(book.source, book.bookId)
    val _ = cacheManager?.clearBook(voice.core.data.BookId(OnlineUri.buildBookUri(book.source, book.bookId)))
    updatePlaybackState {
      booksStore.updateData { current ->
        current.filterNot { it.key == key }
      }
      playbackCatalog?.resetSessionPosition(key)
    }
    chapterStore.remove(key)
    coverStore.remove(key)
  }

  private suspend fun updatePlaybackState(update: suspend () -> Unit) {
    val catalog = playbackCatalog
    if (catalog == null) update() else catalog.withPositionWriteLock(update)
  }

  /**
   * Downloads covers for shelf records that still point at a remote url. Runs
   * at app start, one cover at a time; a book whose cover cannot be fetched
   * right now simply keeps its remote url and is retried next start.
   *
   * A record whose local file is gone (the book was removed from the shelf and
   * restored, or the folder was cleaned) goes back to the url it came from, so
   * the cover shows again and gets localized by the next run.
   */
  public suspend fun backfillCovers() {
    val books = runCatching { booksStore.data.first() }.getOrDefault(emptyList())
    for (book in books) {
      val existing = coverStore.file(book.key)
      if (book.cover.startsWith("http")) {
        // a file may already exist while the record is still remote (a previous
        // rewrite failed after the download): serve it without re-downloading
        if (existing != null) {
          rewriteRecordCover(book.key, existing)
        } else {
          rewriteCoverToLocalFile(book.key, book.cover)
        }
        continue
      }
      if (existing != null) continue
      val url = book.coverUrl?.takeIf { it.startsWith("http") } ?: continue
      fallBackToRemoteCover(book.key, url)
    }
  }

  /** Points a record with a missing cover file at [url], then localizes it. */
  private suspend fun fallBackToRemoteCover(
    key: String,
    url: String,
  ) {
    runCatching {
      booksStore.updateData { books ->
        books.map { book -> if (book.key == key) book.copy(cover = url) else book }
      }
    }.onFailure { Logger.w("Could not fall back to the remote cover of $key: $it") }
    rewriteCoverToLocalFile(key, url)
  }

  /**
   * Downloads [url] and rewrites the shelf record's cover to the local file,
   * so covers load from disk instead of the network whenever Coil's shared
   * image cache has evicted them. A failure keeps the remote url: the cover
   * then loads as before and the next start retries via [backfillCovers].
   */
  private suspend fun rewriteCoverToLocalFile(
    key: String,
    url: String,
  ) {
    val bytes = runCatching { downloadCoverBytes(url) }
      .onFailure { Logger.w("Could not download the cover of $key: $it") }
      .getOrNull()
      ?: return
    val stored = runCatching { coverStore.write(key, bytes) }
      .onFailure { Logger.w("Could not store the cover of $key: $it") }
      .getOrNull()
      ?: return
    rewriteRecordCover(key, stored, expectedRemoteUrl = url)
  }

  /**
   * Points the shelf record at the local cover file - but only while the
   * record still carries a remote url (and for downloads: the exact url the
   * file came from), so a re-add with a fresher cover is not rolled back by a
   * slow download, and an already local record is left alone.
   */
  private suspend fun rewriteRecordCover(
    key: String,
    file: File,
    expectedRemoteUrl: String? = null,
  ) {
    runCatching {
      booksStore.updateData { books ->
        books.map { book ->
          val matches = book.key == key &&
            book.cover.startsWith("http") &&
            (expectedRemoteUrl == null || book.cover == expectedRemoteUrl)
          // the url stays next to the file: [backfillCovers] needs it when
          // the file is gone
          if (matches) book.copy(cover = file.toURI().toString(), coverUrl = book.cover) else book
        }
      }
    }.onFailure { Logger.w("Could not rewrite the cover of $key to the local file: $it") }
  }

  private suspend fun downloadCoverBytes(url: String): ByteArray? {
    return withContext(Dispatchers.IO) {
      coverHttpClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
        if (!response.isSuccessful) return@withContext null
        val input = response.body.byteStream()
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8_192)
        var total = 0
        while (true) {
          val read = input.read(chunk)
          if (read < 0) break
          total += read
          if (total > MAX_COVER_BYTES) return@withContext null
          out.write(chunk, 0, read)
        }
        val bytes = out.toByteArray()
        // an error page must not replace a cover: Coil could not decode it and
        // the record would stay pointed at an undecodable file forever
        if (!looksLikeImage(bytes)) return@withContext null
        bytes
      }
    }
  }

  /** Common image magic numbers; html/xml error pages are rejected. Unknown
   *  binary formats pass - Coil sniffs them exactly like it does today. */
  private fun looksLikeImage(bytes: ByteArray): Boolean {
    if (bytes.size < 12) return false
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return when {
      b0 == 0xFF && b1 == 0xD8 -> true // jpeg
      b0 == 0x89 && b1 == 0x50 -> true // png
      b0 == 0x47 && b1 == 0x49 -> true // gif
      b0 == 0x42 && b1 == 0x4D -> true // bmp
      b0 == 0x52 && (bytes[8].toInt() and 0xFF) == 0x57 -> true // webp (RIFF....WEBP)
      else -> !String(bytes, 0, 8, Charsets.US_ASCII).contains('<')
    }
  }

  public suspend fun shelfBook(key: String): OnlineBook? {
    return booksStore.data.first().firstOrNull { it.key == key }
  }

  /**
   * Verifies a base url / credential pair by performing a real card key
   * login. Throws [OnlineSourceException] on failure; on success the token
   * is persisted so the next request is already authenticated.
   */
  public suspend fun verify(
    baseUrl: String,
    credential: String,
  ): String {
    val token = client.login(baseUrl, credential)
    tokenStore.updateData { token }
    cachedToken = token
    return token
  }

  /** Drops the cached token (e.g. after the server address changed). */
  public suspend fun invalidateToken() {
    tokenStore.updateData { "" }
    cachedToken = null
  }

  /** Writes the settings coming from the preferences screen. */
  public suspend fun configure(
    enabled: Boolean,
    baseUrl: String,
    credential: String,
  ) {
    if (credential != credentialStore.data.first() || baseUrl != baseUrlStore.data.first()) {
      // credentials changed: drop the cached token
      tokenStore.updateData { "" }
      cachedToken = null
    }
    baseUrlStore.updateData { baseUrl.trim() }
    credentialStore.updateData { credential.trim() }
    enabledStore.updateData { enabled }
  }

  public fun baseUrlFlow(): Flow<String> = baseUrlStore.data

  private suspend fun authed(): Pair<String, String> {
    val base = baseUrlStore.data.first()
    val token = obtainToken()
    return base to token
  }

  private fun ensureAudioRateLimitElapsed(key: String) {
    val limit = audioRateLimits[key] ?: return
    val remaining = limit.retryAtElapsedMs - SystemClock.elapsedRealtime()
    if (remaining <= 0L) {
      audioRateLimits.remove(key, limit)
      return
    }
    throw OnlineSourceException(
      message = limit.message ?: "HTTP $HTTP_TOO_MANY_REQUESTS: source is rate limited",
      httpStatusCode = HTTP_TOO_MANY_REQUESTS,
      retryAfterMs = remaining,
      isRetryable = false,
    )
  }

  private suspend fun obtainToken(): String {
    cachedToken?.let { if (it.isNotBlank()) return it }
    val stored = tokenStore.data.first()
    if (stored.isNotBlank()) {
      cachedToken = stored
      return stored
    }
    return login()
  }

  private suspend fun login(): String = loginMutex.withLock {
    val stored = tokenStore.data.first()
    if (stored.isNotBlank()) {
      cachedToken = stored
      return stored
    }
    val base = baseUrlStore.data.first()
    val credential = credentialStore.data.first()
    val token = client.login(base, credential)
    tokenStore.updateData { token }
    cachedToken = token
    token
  }

  /**
   * Runs [block]; on a 401 the token is refreshed once and the call retried.
   */
  private suspend fun <T> withRelogin(block: suspend (String) -> T): T {
    val token = obtainToken()
    return try {
      block(token)
    } catch (e: OnlineSourceException) {
      if (!e.requiresRelogin) throw e
      tokenStore.updateData { "" }
      cachedToken = null
      block(login())
    }
  }

  public companion object {

    /**
     * Orders [items] according to user preference in [order], preserving the
     * original relative order for items with matching keys or unlisted sources.
     */
    public fun <T> sortBySourceOrder(
      items: List<T>,
      order: List<String>,
      sourceKey: (T) -> String,
    ): List<T> = sortByOrder(items, order, sourceKey)

    /** Orders recommendation slots by their persisted group ids. */
    public fun <T> sortByGroupOrder(
      items: List<T>,
      order: List<String>,
      groupKey: (T) -> String,
    ): List<T> = sortByOrder(items, order, groupKey)

    private fun <T> sortByOrder(
      items: List<T>,
      order: List<String>,
      key: (T) -> String,
    ): List<T> {
      if (order.isEmpty() || items.size <= 1) return items
      val rank = HashMap<String, Int>(order.size)
      order.forEachIndexed { index, id -> rank.putIfAbsent(id, index) }
      return items.withIndex()
        .sortedWith(
          compareBy<IndexedValue<T>> { rank[key(it.value)] ?: Int.MAX_VALUE }
            .thenBy { it.index },
        )
        .map { it.value }
    }

    /** Covers are small; anything bigger is not a cover (or a hostile source). */
    private const val MAX_COVER_BYTES = 10 * 1024 * 1024
    private const val HTTP_TOO_MANY_REQUESTS = 429
    private const val MIN_AUDIO_RATE_LIMIT_MS = 1_000L
    private const val DEFAULT_AUDIO_RATE_LIMIT_MS = 30_000L
    private const val MAX_AUDIO_RATE_LIMIT_MS = 24 * 60 * 60 * 1_000L
    private const val MAX_AUDIO_RATE_LIMITS = 64
  }

  private class EmptyStringListStore : DataStore<List<String>> {
    private val state = MutableStateFlow<List<String>>(emptyList())
    override val data: Flow<List<String>> = state
    override suspend fun updateData(transform: suspend (t: List<String>) -> List<String>): List<String> {
      val updated = transform(state.value)
      state.value = updated
      return updated
    }
  }

  private data class AudioRateLimit(
    val message: String?,
    val retryAtElapsedMs: Long,
  )
}
