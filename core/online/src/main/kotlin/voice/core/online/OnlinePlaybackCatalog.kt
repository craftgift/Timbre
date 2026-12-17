package voice.core.online

import android.os.SystemClock
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.logging.api.Logger
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** Why the playback of an online chapter could not be resolved. */
public enum class OnlinePlaybackErrorKind {
  /** The server could not be reached or a request failed. */
  NETWORK,

  /** The access key was rejected. */
  AUTH,

  /** The source has no audio for this chapter. */
  CONTENT,
}

/** Emitted when an online chapter could not be resolved for playback. */
public data class OnlinePlaybackError(
  /** The book in its canonical `online://book/...` form. */
  val bookUri: String,
  /** The source specific chapter id. */
  val chapterId: String,
  val kind: OnlinePlaybackErrorKind,
  val detail: String?,
)

/**
 * One resolve, kept whole instead of collapsed to null: a manual cache run has
 * no playback dialog to show, so it needs the source's own words to tell the
 * user why a chapter could not be fetched.
 */
public sealed interface StreamResolution {
  public data class Success(val stream: ResolvedStream) : StreamResolution

  /** [detail] is what the source or the network said, null when they said nothing. */
  public data class Failure(
    val kind: OnlinePlaybackErrorKind,
    val detail: String?,
    val httpStatusCode: Int? = null,
    val retryAfterMs: Long? = null,
    val isRetryable: Boolean = kind == OnlinePlaybackErrorKind.NETWORK &&
      (httpStatusCode == null || httpStatusCode == 408 || httpStatusCode in 500..599),
  ) : StreamResolution
}

/** Keeps a source API resolution failure distinguishable from media/CDN IO. */
public class OnlineStreamResolutionException(public val failure: StreamResolution.Failure) :
  IOException(failure.detail ?: "Online stream URL resolution failed")

/**
 * Bridges the online source into the playback pipeline:
 * - synthesizes a [Book] (with `online://play?...` chapter uris) for books on
 *   the shelf, so the regular MediaItem machinery works without Room,
 * - resolves chapter uris to the direct streaming urls the sources hand out.
 */
@Inject
@SingleIn(AppScope::class)
public class OnlinePlaybackCatalog(
  private val service: OnlineSourceService,
  @OnlineSourceBooksStore private val booksStore: DataStore<List<OnlineBook>>,
  private val chapterStore: OnlineChapterStore,
) {

  private val stateLock = Any()
  private val positionWriteMutex = Mutex()

  /** Chapter the user tapped in the search dialog, keyed by [OnlineBookRef.key]. */
  private val pendingStarts = mutableMapOf<String, String>()

  /** Last known playback position per book key, so re-assembly resumes. */
  private val positions = mutableMapOf<String, OnlinePosition>()

  /** Invalidates position writes queued before a restore, removal or explicit start. */
  private val positionEpochs = mutableMapOf<String, Long>()

  /**
   * Books whose old player session is still being torn down after a restore.
   * The player keeps reporting its pre-restore chapter until it processes the
   * reset, so those writes must not overwrite the just-restored position.
   */
  private val positionWriteBlocked = mutableSetOf<String>()

  /**
   * The position that was last written to the shelf store, keyed by book key.
   * [positions] is the fresher in-memory copy; this one survives process death.
   */
  private val persistedPositions = HashMap<String, OnlinePosition>()

  /** When the position of a book was persisted last, so writes can be throttled. */
  private val lastPositionPersistAt = HashMap<String, Long>()

  /**
   * Owns the throttled position persistence. Positions arrive several times
   * per second on the caller's thread (often main); the store write happens
   * here instead of a blocking bridge.
   */
  private val persistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

  /**
   * Books whose chapters were fetched in the search dialog and whose playback
   * was started without adding them to the shelf: the player can still
   * assemble the book from here, the shelf simply does not show them.
   * Entries are also consulted wherever the shelf lookup misses for books
   * that were never added.
   */
  private val pendingBooks = ConcurrentHashMap<String, OnlineBook>()

  /**
   * Books assembled for playback in this session (shelf or stash). The resolve
   * step runs after assembly on the player thread; without this the title of
   * a search-stashed book would be lost once [book] consumed the stash.
   */
  private val assembledBooks = ConcurrentHashMap<String, OnlineBook>()

  /**
   * Canonical book uris whose stream url is being resolved right now (a resolve
   * may download the chapter first and can take a while). Counted per book: the
   * player re-opens a chapter on every seek, and several books are resolved
   * over a session, so a single flag would light up the loading ring of another
   * book and would go off as soon as the first of two resolves returns.
   */
  private val resolvingCounts = mutableMapOf<String, Int>()
  private val _resolvingBooks = MutableStateFlow<Set<String>>(emptySet())
  public val resolvingBooks: StateFlow<Set<String>> get() = _resolvingBooks

  /**
   * Streaming urls the sources handed out, keyed by the canonical chapter uri.
   * The player opens a chapter again on every seek (and the auto rewind seeks
   * on pause), so without the cache each of those re-runs the resolution - an
   * api round trip per seek, together with a loading ring for a chapter that
   * already plays.
   */
  private val streamUrls = object : LinkedHashMap<String, CachedStreamUrl>(0, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedStreamUrl>): Boolean {
      return size > MAX_CACHED_STREAM_URLS
    }
  }

  /**
   * In-flight resolve jobs keyed by chapter uri. ExoPlayer and the duration
   * probe can open the same chapter concurrently; coalescing them avoids two
   * full download/API round trips on a cold start.
   */
  private val inFlightResolves = ConcurrentHashMap<String, Deferred<StreamResolution>>()

  /**
   * Bumped by [invalidateStreamUrl] so a resolve that outlives an invalidate
   * cannot re-publish a rejected url into [streamUrls].
   */
  private val streamUrlEpoch = ConcurrentHashMap<String, Int>()

  /** Bumped whenever a measured duration lands, so the UI can rebuild. */
  private val _durationsVersion = MutableStateFlow(0)
  public val durationsVersion: kotlinx.coroutines.flow.StateFlow<Int> get() = _durationsVersion

  /**
   * Bumped whenever a playback setting (skip silence, skip intro/outro, speed,
   * gain) is persisted, so the player screen re-assembles the book and the
   * toggles reflect the change immediately instead of after a restart.
   */
  private val _settingsVersion = MutableStateFlow(0)
  public val settingsVersion: kotlinx.coroutines.flow.StateFlow<Int> get() = _settingsVersion

  private val chapterWindows = ChapterWindowRequests()
  private val _chapterWindowsVersion = MutableStateFlow(0)
  public val chapterWindowsVersion: StateFlow<Int> get() = _chapterWindowsVersion

  public suspend fun supportsChapterPaging(bookId: BookId): Boolean {
    val ref = OnlineUri.parseBookUri(bookId.value) ?: return false
    return service.supportsChapterPaging(ref.source)
  }

  /** Extends an opted-in source near its tail; [force] requests only at the actual tail. */
  public suspend fun ensureChapterWindow(
    bookId: BookId,
    chapterId: ChapterId,
    force: Boolean = false,
  ) {
    ensureChapterWindowInternal(bookId, chapterId, force, reportErrors = false)
  }

  /**
   * Same as [ensureChapterWindow] for an explicit user action (tapping next),
   * where a failure should surface in the playback error dialog. Background
   * extension and automatic end-of-chapter retries keep using the silent
   * [ensureChapterWindow] so they never interrupt playback with a popup.
   */
  public suspend fun ensureChapterWindowForPlayback(
    bookId: BookId,
    chapterId: ChapterId,
    force: Boolean = false,
  ) {
    ensureChapterWindowInternal(bookId, chapterId, force, reportErrors = true)
  }

  private suspend fun ensureChapterWindowInternal(
    bookId: BookId,
    chapterId: ChapterId,
    force: Boolean,
    reportErrors: Boolean,
  ) {
    val ref = OnlineUri.parse(chapterId.value) ?: return
    if (OnlineUri.buildBookUri(ref.source, ref.bookId) != bookId.value) return
    val key = OnlineBookRef(ref.source, ref.bookId).key
    chapterWindows.withLock(key) { isCurrent ->
      if (!isCurrent() || !service.supportsChapterPaging(ref.source)) return@withLock
      val assembled = assembleOnline(bookId, isCurrent) ?: return@withLock
      if (!isCurrent()) return@withLock
      val chapters = try {
        service.extendChapterWindow(
          source = ref.source,
          bookId = ref.bookId,
          currentChapterId = ref.chapterId,
          knownChapters = assembled.chapters,
          force = force,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (reportErrors) reportChapterWindowFailure(ref, e.message)
        throw e
      } ?: return@withLock
      if (!isCurrent() || chapters == assembled.chapters) return@withLock
      storeFetchedChapters(key, chapters, isCurrent)
      synchronized(chapterWindows) {
        if (!isCurrent()) return@withLock
        pendingBooks.computeIfPresent(key) { _, book -> book.copy(chapters = chapters) }
        assembledBooks.computeIfPresent(key) { _, book -> book.copy(chapters = chapters) }
      }
      _chapterWindowsVersion.update { it + 1 }
    }
  }

  /**
   * Durations measured from the actual stream, keyed by the canonical chapter
   * uri. Sources that do not report durations get corrected here after the
   * first play of a chapter.
   */
  private val measuredDurations = ConcurrentHashMap<String, Long>()

  /**
   * Last shelf representation built per online book. Every shelf emission used
   * to rebuild all online books, re-encoding every chapter id: a 1600 chapter
   * book turned leaving the player into a several hundred millisecond main
   * thread stall. Entries are dropped as soon as the record or its chapter
   * list changes.
   */
  private val localBookCache = object : LinkedHashMap<String, LocalBookEntry>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LocalBookEntry>): Boolean = size > LOCAL_BOOK_CACHE_SIZE
  }

  private val _playbackErrors = MutableSharedFlow<OnlinePlaybackError>(extraBufferCapacity = 1)

  /** Playback resolution failures, deduplicated, for the UI to surface. */
  public val playbackErrors: SharedFlow<OnlinePlaybackError> = _playbackErrors

  private var lastErrorKey: String? = null
  private var lastErrorAt = 0L

  init {
    service.playbackCatalog = this
  }

  internal suspend fun withPositionWriteLock(update: suspend () -> Unit) {
    positionWriteMutex.withLock { update() }
  }

  /**
   * Keys whose playback session was just reset (a restore or a shelf removal
   * rewrote the book underneath the player). The player listens and drops its
   * stale playlist, so the next open reassembles from the restored data
   * instead of showing what was assembled before.
   */
  private val _sessionResets = MutableSharedFlow<String>(extraBufferCapacity = 8)
  public val sessionResets: SharedFlow<String> = _sessionResets

  internal fun invalidateAllChapters() {
    chapterWindows.invalidateAll()
    assembledBooks.clear()
    pendingBooks.replaceAll { _, book -> book.copy(chapters = emptyList()) }
  }

  internal fun invalidateChapters(
    source: String,
    bookId: String,
  ) {
    val key = OnlineBookRef(source, bookId).key
    chapterWindows.invalidate(key)
    assembledBooks.remove(key)
    pendingBooks[key]?.let { pending -> pendingBooks[key] = pending.copy(chapters = emptyList()) }
  }

  internal suspend fun resetSessionPosition(key: String) {
    chapterWindows.invalidate(key)
    val playerListening = _sessionResets.subscriptionCount.value > 0
    synchronized(stateLock) {
      positionEpochs[key] = (positionEpochs[key] ?: 0L) + 1L
      if (playerListening) positionWriteBlocked += key
      pendingStarts.remove(key)
      positions.remove(key)
      persistedPositions.remove(key)
      lastPositionPersistAt.remove(key)
      localBookCache.remove(key)
    }
    pendingBooks.remove(key)
    assembledBooks.remove(key)
    _settingsVersion.update { it + 1 }
    // suspend rather than tryEmit: restoring many online books at once must
    // not drop a key behind the bounded replay buffer, because its stale
    // playlist would then survive the restore unnoticed
    _sessionResets.emit(key)
  }

  /**
   * Called by the player after it dropped the stale playlist of a reset book.
   * Until then every position report belongs to the pre-restore session.
   */
  public fun acknowledgeSessionReset(key: String) {
    synchronized(stateLock) {
      positionWriteBlocked.remove(key)
    }
  }

  /** The catalog key a playback [bookId] addresses, or null when it is not online. */
  public fun keyOf(bookId: BookId): String? {
    return OnlineUri.parseBookUri(bookId.value)?.key
  }

  /** True when [bookId] addresses a book of the online source. */
  public fun isOnlineBookId(bookId: BookId): Boolean {
    return OnlineUri.parseBookUri(bookId.value) != null
  }

  /**
   * Whether the source behind [bookId] can provide subtitles. Local books are
   * never subtitle-capable; the source backends answer per capability.
   */
  public suspend fun subtitlesSupported(bookId: BookId): Boolean {
    val ref = OnlineUri.parseBookUri(bookId.value) ?: return false
    return service.subtitlesSupported(ref.source, ref.bookId)
  }

  /**
   * Subtitle cues of one chapter, relative to the chapter start. An empty
   * list means the chapter has none (or the book is not online).
   */
  public suspend fun subtitles(
    bookId: BookId,
    chapterId: ChapterId,
  ): List<OnlineSubtitleCue> {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return emptyList()
    val chapterRef = OnlineUri.parse(chapterId.value) ?: return emptyList()
    if (chapterRef.source != bookRef.source || chapterRef.bookId != bookRef.bookId) {
      return emptyList()
    }
    return service.subtitles(bookRef.source, bookRef.bookId, chapterRef.chapterId)
  }

  /**
   * The standalone cover url a chapter carries (e.g. a radio track's album
   * art), or null when the chapter has none / the book is not online. The
   * playback screen falls back to the book cover for null.
   */
  public suspend fun chapterCover(
    bookId: BookId,
    chapterId: ChapterId,
  ): String? {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return null
    val chapterRef = OnlineUri.parse(chapterId.value) ?: return null
    if (chapterRef.source != bookRef.source || chapterRef.bookId != bookRef.bookId) {
      return null
    }
    return chapterFor(chapterRef)?.cover?.takeIf { it.isNotBlank() }
  }

  /**
   * The books on the online shelf, with their persisted chapter lists merged
   * in from [chapterStore] (the shelf record itself stays metadata-only since
   * the chapter split). Emits on every position, chapter or settings change.
   */
  public fun shelfBooks(): Flow<List<OnlineBook>> {
    return combine(booksStore.data, chapterStore.loadedChapters) { books, chapters ->
      books.map { book ->
        if (book.chapters.isEmpty()) {
          chapters[book.key]?.let { stored -> book.copy(chapters = stored) } ?: book
        } else {
          book
        }
      }
    }
  }

  /**
   * Persists [transform] onto the online book everywhere it lives: the pending
   * and assembled in-memory copies and the shelf DataStore. The per-book
   * playback settings (skip intro/outro, skip silence, speed, gain) of an
   * online book live here - the book has no Room row to persist them to.
   */
  private suspend fun mutatePersistedBook(
    bookId: BookId,
    transform: (OnlineBook) -> OnlineBook,
  ) {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return
    pendingBooks[bookRef.key]?.let { pendingBooks[bookRef.key] = transform(it) }
    assembledBooks[bookRef.key]?.let { assembledBooks[bookRef.key] = transform(it) }
    runCatching {
      booksStore.updateData { books ->
        books.map { book ->
          if (book.key == bookRef.key) transform(book) else book
        }
      }
    }.onFailure { Logger.w("Failed to persist an online book setting of ${bookRef.key}: $it") }
    // tell the UI the setting changed: the synthesized book of the player
    // screen is otherwise only assembled once and the toggle would stay
    // visually unchanged until the app restarts. update{} because several
    // settings can be persisted concurrently and a read-modify-write may
    // otherwise drop an increment
    _settingsVersion.update { it + 1 }
  }

  /** Persists the intro skip of an online book (in milliseconds). */
  public suspend fun setSkipIntro(
    bookId: BookId,
    skipMs: Long,
  ) {
    mutatePersistedBook(bookId) { it.copy(skipIntroMs = skipMs.coerceAtLeast(0L)) }
  }

  /** Persists the outro skip of an online book (in milliseconds). */
  public suspend fun setSkipOutro(
    bookId: BookId,
    skipMs: Long,
  ) {
    mutatePersistedBook(bookId) { it.copy(skipOutroMs = skipMs.coerceAtLeast(0L)) }
  }

  /** Persists whether silence skipping is enabled for an online book. */
  public suspend fun setSkipSilence(
    bookId: BookId,
    skipSilence: Boolean,
  ) {
    mutatePersistedBook(bookId) { it.copy(skipSilence = skipSilence) }
  }

  /** Persists the playback speed of an online book. */
  public suspend fun setPlaybackSpeed(
    bookId: BookId,
    speed: Float,
  ) {
    mutatePersistedBook(bookId) { it.copy(playbackSpeed = speed) }
  }

  /** Persists the volume gain of an online book in decibels. */
  public suspend fun setGain(
    bookId: BookId,
    gain: Float,
  ) {
    mutatePersistedBook(bookId) { it.copy(gain = gain) }
  }

  /**
   * Re-fetches the chapter list of [bookId] from the source and stores it.
   * Durations measured from real streams, the playback position and the skip
   * settings survive the update; a failed or empty fetch keeps the stored
   * chapters untouched so playback continues with them.
   *
   * [OnlineChapterRefreshMode.Preserve] is the historical behavior and keeps
   * a paged source's saved window; [OnlineChapterRefreshMode.Replace] is for
   * dynamic lists and swaps that window for the freshly fetched first page.
   */
  public suspend fun refreshChapters(
    bookId: BookId,
    mode: OnlineChapterRefreshMode = OnlineChapterRefreshMode.Preserve,
  ): OnlineChapterRefreshResult {
    val bookRef = OnlineUri.parseBookUri(bookId.value)
      ?: return OnlineChapterRefreshResult.Failed(null)
    if (runCatching { service.shelfBook(bookRef.key) }.getOrNull() == null) {
      return OnlineChapterRefreshResult.Failed(null)
    }
    val paged = service.supportsChapterPaging(bookRef.source)
    if (paged && mode == OnlineChapterRefreshMode.Replace) {
      return chapterWindows.withLock(bookRef.key) { isCurrent ->
        if (!isCurrent()) return@withLock OnlineChapterRefreshResult.Failed(null)
        val fresh = try {
          service.reloadPagedChapterWindow(bookRef.source, bookRef.bookId)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Logger.w("Online chapter refresh failed for ${bookRef.key}: $e")
          return@withLock OnlineChapterRefreshResult.Failed(e.message)
        }
        if (!isCurrent()) return@withLock OnlineChapterRefreshResult.Failed(null)
        applyRefreshedChapters(bookRef, fresh, mode, paged = true)
      }
    }
    val fresh = try {
      service.refreshChapters(bookRef.source, bookRef.bookId)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w("Online chapter refresh failed for ${bookRef.key}: $e")
      return OnlineChapterRefreshResult.Failed(e.message)
    }
    return applyRefreshedChapters(bookRef, fresh, mode, paged = paged)
  }

  /** Applies an already-fetched chapter list without re-calling [OnlineSourceService.refreshChapters]. */
  public suspend fun applyChapters(
    bookId: BookId,
    chapters: List<OnlineChapter>,
  ): OnlineChapterRefreshResult {
    val bookRef = OnlineUri.parseBookUri(bookId.value)
      ?: return OnlineChapterRefreshResult.Failed(null)
    if (runCatching { service.shelfBook(bookRef.key) }.getOrNull() == null) {
      return OnlineChapterRefreshResult.Failed(null)
    }
    val paged = service.supportsChapterPaging(bookRef.source)
    return applyRefreshedChapters(bookRef, chapters, paged = paged)
  }

  private suspend fun applyRefreshedChapters(
    bookRef: OnlineBookRef,
    fresh: List<OnlineChapter>,
    mode: OnlineChapterRefreshMode = OnlineChapterRefreshMode.Preserve,
    paged: Boolean,
  ): OnlineChapterRefreshResult {
    val replace = paged && mode == OnlineChapterRefreshMode.Replace
    // A page is not a replacement directory. Preserve a saved window and its
    // position; playback extends it through ensureChapterWindow instead.
    // A user-chosen Replace swaps in the fresh first page for dynamic lists.
    val refreshed = if (paged && !replace) {
      chapterStore.chapters(bookRef.key).ifEmpty { fresh }
    } else {
      fresh
    }
    if (refreshed.isEmpty()) {
      return OnlineChapterRefreshResult.Failed(null)
    }
    var added = 0
    var replaced = false
    val freshIds = refreshed.map { it.id }.toSet()
    // merged against the freshest stored list under the store lock, so a
    // duration measured while the refresh ran is not rolled back
    runCatching {
      chapterStore.update(bookRef.key) { stored ->
        val oldById = stored.associateBy { it.id }
        added = refreshed.count { it.id !in oldById }
        val merged = refreshed.map { chapter ->
          val measured = measuredDurations[OnlineUri.build(bookRef.source, bookRef.bookId, chapter.id)]
          val previous = oldById[chapter.id]
          when {
            measured != null && measured > 0L -> chapter.copy(durationSeconds = (measured / 1_000L).toInt())
            previous != null && chapter.durationSeconds <= 0 && previous.durationSeconds > 0 ->
              chapter.copy(durationSeconds = previous.durationSeconds)
            else -> chapter
          }
        }
        if (replace) replaced = merged != stored
        merged
      }
    }.onFailure {
      Logger.w("Failed to persist refreshed online chapters of ${bookRef.key}: $it")
      if (replace) service.invalidateChapters(bookRef.source, bookRef.bookId)
      return OnlineChapterRefreshResult.Failed(it.message)
    }
    try {
      positionWriteMutex.withLock {
        var committed: OnlinePosition? = null
        booksStore.updateData { books ->
          books.map { book ->
            if (book.key != bookRef.key) {
              book
            } else {
              val latest = synchronized(stateLock) { positions[bookRef.key] }
                ?: OnlinePosition(book.currentChapterId, book.positionMs)
              val position = if (latest.chapterId.isBlank() || latest.chapterId in freshIds) latest else OnlinePosition("", 0L)
              committed = position
              book.copy(currentChapterId = position.chapterId, positionMs = position.positionMs)
            }
          }
        }
        synchronized(stateLock) {
          committed?.let { persistedPositions[bookRef.key] = it }
          val live = positions[bookRef.key]
          if (live != null && live.chapterId !in freshIds) {
            positions.remove(bookRef.key)
            positionEpochs[bookRef.key] = (positionEpochs[bookRef.key] ?: 0L) + 1L
          }
          if (pendingStarts[bookRef.key]?.let { it !in freshIds } == true) pendingStarts.remove(bookRef.key)
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w("Failed to persist the refreshed online position of ${bookRef.key}: $e")
      return OnlineChapterRefreshResult.Failed(e.message)
    }
    // the session copies hold the previous chapter list: drop them so the
    // next assembly reads the refreshed shelf entry
    assembledBooks.remove(bookRef.key)
    pendingBooks.remove(bookRef.key)
    return when {
      replace && replaced -> OnlineChapterRefreshResult.Replaced(total = refreshed.size)
      added > 0 && !replace -> OnlineChapterRefreshResult.Updated(added = added, total = refreshed.size)
      else -> OnlineChapterRefreshResult.UpToDate(total = refreshed.size)
    }
  }

  /** The user tapped [chapterId]: the next assembly of the book starts there. */
  public fun requestStartAt(
    source: String,
    bookId: String,
    chapterId: String,
  ) {
    val key = OnlineBookRef(source, bookId).key
    synchronized(stateLock) {
      pendingStarts[key] = chapterId
      positionWriteBlocked.remove(key)
      positions.remove(key)
      positionEpochs[key] = (positionEpochs[key] ?: 0L) + 1L
    }
  }

  public fun hasPendingStart(bookId: BookId): Boolean = pendingStartToken(bookId) != null

  public fun pendingStartToken(bookId: BookId): Long? {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return null
    return synchronized(stateLock) {
      if (bookRef.key in pendingStarts) positionEpochs[bookRef.key] else null
    }
  }

  /** Called only after the controller installed and sought the selected book. */
  public fun completePendingStart(
    bookId: BookId,
    token: Long,
  ): Boolean {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return false
    synchronized(stateLock) {
      if (positionEpochs[bookRef.key] != token) return false
      val chapter = pendingStarts.remove(bookRef.key) ?: return false
      positionWriteBlocked.remove(bookRef.key)
      positions[bookRef.key] = OnlinePosition(chapter, 0L)
    }
    persistPosition(bookRef, token)
    return true
  }

  public fun cancelPendingStart(
    bookId: BookId,
    token: Long,
  ) {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return
    synchronized(stateLock) {
      if (positionEpochs[bookRef.key] == token) pendingStarts.remove(bookRef.key)
    }
  }

  /**
   * The most recent playback position kept in memory, ahead of the throttled
   * persistence. Read by surfaces that poll, like the home screen widget.
   */
  public fun livePosition(key: String): OnlineLivePosition? {
    return synchronized(stateLock) {
      positions[key]?.let { OnlineLivePosition(it.chapterId, it.positionMs) }
    }
  }

  public fun updatePosition(
    bookId: BookId,
    chapterId: ChapterId,
    positionMs: Long,
    durationMs: Long = 0L,
  ) {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return
    val chapterRef = OnlineUri.parse(chapterId.value) ?: return
    if (chapterRef.source != bookRef.source || chapterRef.bookId != bookRef.bookId) return
    val position = OnlinePosition(chapterRef.chapterId, positionMs)
    val persistenceEpoch = synchronized(stateLock) {
      if (bookRef.key in pendingStarts || bookRef.key in positionWriteBlocked) return
      positions[bookRef.key] = position
      val persisted = persistedPositions[bookRef.key]
      val due = SystemClock.elapsedRealtime() - (lastPositionPersistAt[bookRef.key] ?: 0L) >= POSITION_PERSIST_INTERVAL_MS
      if (persisted != position && (due || persisted?.chapterId != position.chapterId)) {
        positionEpochs[bookRef.key] ?: 0L
      } else {
        null
      }
    }
    if (persistenceEpoch != null) {
      persistPosition(bookRef, persistenceEpoch)
    }
    if (durationMs > 0L) {
      // the player parsed the whole file: its duration is the ground truth
      // and must replace a polluted estimate from an earlier head probe
      recordMeasuredDuration(
        source = bookRef.source,
        bookId = bookRef.bookId,
        chapterId = chapterRef.chapterId,
        durationMs = durationMs,
        persistOverExisting = true,
      )
    }
  }

  /** Writes the newest session position, serialized with restores and forced flushes. */
  private fun persistPosition(
    bookRef: OnlineBookRef,
    epoch: Long,
  ) {
    persistenceScope.launch {
      try {
        positionWriteMutex.withLock {
          writeCurrentPosition(bookRef.key, epoch)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w("Failed to persist the online playback position of ${bookRef.key}: $e")
      }
    }
  }

  /** Persists the latest positions and returns after the store commits; failures propagate. */
  public suspend fun flushPositions(bookId: BookId? = null) {
    val key = bookId?.let { OnlineUri.parseBookUri(it.value)?.key ?: return }
    withContext(Dispatchers.IO) {
      positionWriteMutex.withLock {
        val keys = synchronized(stateLock) {
          if (key == null) positions.keys.toList() else listOf(key)
        }
        for (bookKey in keys) writeCurrentPosition(bookKey)
      }
    }
  }

  /** Caller holds positionWriteMutex until DataStore commits. */
  private suspend fun writeCurrentPosition(
    key: String,
    expectedEpoch: Long? = null,
  ) {
    val snapshot = synchronized(stateLock) {
      val epoch = positionEpochs[key] ?: 0L
      if (expectedEpoch != null && epoch != expectedEpoch) return
      val position = positions[key] ?: return
      if (persistedPositions[key] == position) return
      position to epoch
    }
    val (position, epoch) = snapshot
    var committed = false
    booksStore.updateData { books ->
      synchronized(stateLock) {
        if ((positionEpochs[key] ?: 0L) != epoch) return@updateData books
        books.map { book ->
          if (book.key == key) {
            committed = true
            book.copy(currentChapterId = position.chapterId, positionMs = position.positionMs)
          } else {
            book
          }
        }
      }
    }
    synchronized(stateLock) {
      if (committed && (positionEpochs[key] ?: 0L) == epoch) {
        persistedPositions[key] = position
        lastPositionPersistAt[key] = SystemClock.elapsedRealtime()
      }
    }
  }

  /**
   * Keeps a book around for playback without adding it to the shelf.
   */
  public fun stashForPlayback(book: OnlineBook) {
    if (pendingBooks.size >= STASH_CAP) {
      pendingBooks.keys.firstOrNull()?.let { pendingBooks.remove(it) }
    }
    pendingBooks[OnlineBookRef(book.source, book.bookId).key] = book
  }

  /**
   * The online book behind [source]/[bookId]: shelf first, then the session
   * maps (search stash, assembled copy). Used by resolve and prefetch paths
   * that run after assembly and cannot rely on the one-shot stash.
   */
  public suspend fun lookupOnlineBook(
    source: String,
    bookId: String,
  ): OnlineBook? {
    val key = "$source::$bookId"
    service.shelfBook(key)?.let { return it }
    pendingBooks[key]?.let { return it }
    assembledBooks[key]?.let { return it }
    return null
  }

  /** A measured stream duration in ms, or null when the chapter was never probed. */
  public fun measuredDurationMs(
    source: String,
    bookId: String,
    chapterId: String,
  ): Long? {
    return measuredDurations[OnlineUri.build(source, bookId, chapterId)]
  }

  /**
   * The remote cover url of an online book (shelf, search stash or assembled
   * copy), or null when unknown. The synthesized [Book] carries no cover, so
   * the player UI and notification use this instead.
   */
  public suspend fun onlineCover(bookId: BookId): String? {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return null
    pendingBooks[bookRef.key]?.cover
      ?.takeIf { it.isNotBlank() }?.let { return it }
    assembledBooks[bookRef.key]?.cover
      ?.takeIf { it.isNotBlank() }?.let { return it }
    return service.shelfBook(bookRef.key)?.cover?.takeIf { it.isNotBlank() }
  }

  /**
   * Synthesizes the [Book] of an online book, or null when [bookId] is not one.
   *
   * The chapter list of a long book is thousands of uris plus objects; building
   * it on the caller's dispatcher (the player composes this on main) froze the
   * navigation transition and left both screens drawn at once. The mapping now
   * runs off the main thread.
   */
  public suspend fun book(bookId: BookId): Book? {
    val assembled = assembleOnline(bookId) ?: return null
    val chapterPrefix = OnlineUri.playPrefix(assembled.bookRef.source, assembled.bookRef.bookId)
    val dataChapters = withContext(Dispatchers.Default) {
      assembled.chapters.map { chapter ->
        val uri = chapterPrefix + OnlineUri.enc(chapter.id)
        Chapter(
          id = ChapterId(uri),
          name = chapter.title,
          // Unknown duration keeps an open-ended mark until playback measures the stream.
          duration = measuredDurations[uri]
            ?: (chapter.durationSeconds.takeIf { it > 0 }?.let { it * 1_000L } ?: 0L),
          fileLastModified = Instant.EPOCH,
          fileSize = 0,
          markData = emptyList(),
        )
      }
    }
    return Book(assembled.content, dataChapters)
  }

  /**
   * Looks up the shelf/stash entry and chapter list needed to play [bookId].
   * Shared by [book] and [content] so prepare does not pay for a full chapter
   * list hydrate only to throw the chapters away.
   */
  private suspend fun assembleOnline(
    bookId: BookId,
    isCurrent: (() -> Boolean)? = null,
  ): AssembledOnline? {
    val bookRef = OnlineUri.parseBookUri(bookId.value) ?: return null
    // shelf first: it is the fresher persisted copy. The search stash is only
    // a fallback for books never added - and it must be peeked, not removed:
    // both the player and the player screen assemble the book, a one-shot
    // stash would starve whichever runs second (search playback that never
    // starts, or a black player screen).
    val onlineBook = service.shelfBook(bookRef.key)
      ?: pendingBooks[bookRef.key]
      ?: return null
    if (isCurrent?.invoke() == false) return null
    rememberAssembled(bookRef.key, onlineBook)
    // session copies (search stash, in-flight refresh) carry their list inline;
    // shelf records keep only metadata and read the list from chapterStore,
    // falling back to the source when neither has one
    val chapters = onlineBook.chapters.ifEmpty {
      runCatching { chapterStore.chapters(bookRef.key) }.getOrDefault(emptyList())
    }.ifEmpty {
      // a book restored from a backup arrives without its list (the backup
      // only carries metadata), so this fetch is the only copy: keeping it
      // makes the next start read the disk instead of opening the player on
      // a black screen while the source is asked again
      runCatching { service.chapters(bookRef.source, bookRef.bookId) }
        .getOrDefault(emptyList())
        .also { fetched -> storeFetchedChapters(bookRef.key, fetched, isCurrent) }
    }
    if (chapters.isEmpty()) return null

    // one encoded prefix for the whole book, built off the caller's thread:
    // this runs when the player screen composes, and a 1600 chapter book froze
    // the navigation transition for a few hundred milliseconds
    val chapterPrefix = OnlineUri.playPrefix(bookRef.source, bookRef.bookId)
    val chapterIds = withContext(Dispatchers.Default) {
      chapters.map { ChapterId(chapterPrefix + OnlineUri.enc(it.id)) }
    }
    val (startIndex, startPosition) = synchronized(stateLock) {
      val pendingIndex = pendingStarts[bookRef.key]
        ?.let { pending -> chapters.indexOfFirst { it.id == pending } }
      val saved = positions[bookRef.key]
      // the position persisted on the shelf entry survives process death; the
      // session maps win because they are fresher
      val persisted = onlineBook.currentChapterId.takeIf { it.isNotBlank() && onlineBook.positionMs >= 0L }
      when {
        pendingIndex != null && pendingIndex >= 0 -> pendingIndex to 0L
        saved != null && chapters.any { it.id == saved.chapterId } -> {
          chapters.indexOfFirst { it.id == saved.chapterId } to saved.positionMs
        }
        persisted != null && chapters.any { it.id == persisted } -> {
          chapters.indexOfFirst { it.id == persisted } to onlineBook.positionMs
        }
        else -> 0 to 0L
      }
    }

    val content = BookContent(
      id = bookId,
      playbackSpeed = onlineBook.playbackSpeed,
      skipSilence = onlineBook.skipSilence,
      isActive = true,
      lastPlayedAt = Instant.ofEpochMilli(onlineBook.addedAt),
      author = onlineBook.author.ifBlank { null },
      name = onlineBook.title,
      addedAt = Instant.ofEpochMilli(onlineBook.addedAt),
      chapters = chapterIds,
      currentChapter = chapterIds[startIndex],
      positionInChapter = startPosition.coerceAtLeast(0L),
      cover = coverFileOf(onlineBook.cover),
      gain = onlineBook.gain,
      genre = null,
      narrator = null,
      series = null,
      part = null,
      skipIntro = onlineBook.skipIntroMs,
      skipOutro = onlineBook.skipOutroMs,
    )
    return AssembledOnline(bookRef = bookRef, content = content, chapters = chapters)
  }

  /**
   * Writes a chapter list that came from the source to [chapterStore], so the
   * next start reads it from disk instead of a network round trip.
   *
   * Only books without a stored list get here: a book added through the search
   * dialog already has one, and a book restored from a backup has none because
   * the backup carries metadata only. Without this the player showed its
   * loading screen on every cold start of such a book.
   */
  private suspend fun storeFetchedChapters(
    key: String,
    chapters: List<OnlineChapter>,
    isCurrent: (() -> Boolean)? = null,
  ) {
    if (chapters.isEmpty()) return
    try {
      if (isCurrent == null) {
        chapterStore.put(key, chapters)
      } else {
        val _ = chapterStore.update(key) { stored -> if (isCurrent()) chapters else stored }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      // the store is an optimization: a failing disk must not stop playback
      Logger.w(e, "Could not store the chapter list of $key")
    }
  }

  /**
   * The local cover file a shelf record points at, or null while the record
   * still carries the remote url (or none at all).
   *
   * Carrying it into [BookContent.cover] means every consumer builds its
   * artwork from the same place - the shelf card, the player screen and the
   * [MediaItem]s of the playlist. Leaving it null forced the player to patch
   * the artwork of the items it assembled itself, which every other writer of
   * the playlist (the import/refresh synchronizer) knew nothing about: the
   * media session then advertised chapters without any artwork uri, and the
   * notification, lock screen and dynamic island lost the cover.
   */
  private fun coverFileOf(cover: String): File? {
    if (!cover.startsWith("file:")) return null
    // File.toURI() writes file:/data/... - strip the scheme, keep the path
    val path = cover.removePrefix("file:").removePrefix("//")
    return File(path).takeIf { it.isFile }
  }

  private data class AssembledOnline(
    val bookRef: OnlineBookRef,
    val content: BookContent,
    val chapters: List<OnlineChapter>,
  )

  /**
   * Builds a display [Book] purely from locally stored data (no network), so
   * the shelf can show online books. [chapters] is the persisted list from
   * [OnlineChapterStore]; the record itself only carries metadata since the
   * chapter split. Playback still goes through [book], which may fetch
   * fresher chapters.
   */
  public fun localBook(
    onlineBook: OnlineBook,
    chapters: List<OnlineChapter> = emptyList(),
  ): Book {
    synchronized(stateLock) {
      val cached = localBookCache[onlineBook.key]
      if (cached != null && cached.onlineBook == onlineBook &&
        (cached.chapters === chapters || cached.chapters == chapters)
      ) {
        return cached.book
      }
    }
    val book = buildLocalBook(onlineBook, chapters)
    synchronized(stateLock) {
      localBookCache[onlineBook.key] = LocalBookEntry(onlineBook, chapters, book)
    }
    return book
  }

  private fun buildLocalBook(
    onlineBook: OnlineBook,
    chapters: List<OnlineChapter>,
  ): Book {
    val bookRef = OnlineBookRef(onlineBook.source, onlineBook.bookId)
    val bookId = BookId(OnlineUri.buildBookUri(onlineBook.source, onlineBook.bookId))
    val chapterList = chapters.ifEmpty { onlineBook.chapters }.ifEmpty {
      listOf(OnlineChapter(id = onlineBook.bookId, title = onlineBook.title, durationSeconds = 0, order = 1))
    }
    // encoded once for the whole book instead of twice per chapter
    val chapterPrefix = OnlineUri.playPrefix(bookRef.source, bookRef.bookId)
    val chapterIds = chapterList.map { ChapterId(chapterPrefix + OnlineUri.enc(it.id)) }
    // the persisted position feeds the shelf card progress; without it a
    // resumed book would always show "not started" until it was played again
    val persistedIndex = onlineBook.currentChapterId.takeIf { it.isNotBlank() }
      ?.let { id -> chapterList.indexOfFirst { it.id == id } }
      ?.takeIf { it >= 0 }
    val content = BookContent(
      id = bookId,
      playbackSpeed = onlineBook.playbackSpeed,
      skipSilence = onlineBook.skipSilence,
      isActive = false,
      lastPlayedAt = Instant.ofEpochMilli(onlineBook.addedAt),
      author = onlineBook.author.ifBlank { null },
      name = onlineBook.title,
      addedAt = Instant.ofEpochMilli(onlineBook.addedAt),
      chapters = chapterIds,
      currentChapter = chapterIds[persistedIndex ?: 0],
      positionInChapter = persistedIndex?.let { onlineBook.positionMs }?.coerceAtLeast(0L) ?: 0L,
      cover = coverFileOf(onlineBook.cover),
      gain = onlineBook.gain,
      genre = null,
      narrator = null,
      series = null,
      part = null,
      skipIntro = onlineBook.skipIntroMs,
      skipOutro = onlineBook.skipOutroMs,
    )
    val dataChapters = chapterList.map { chapter ->
      val uri = chapterPrefix + OnlineUri.enc(chapter.id)
      Chapter(
        id = ChapterId(uri),
        name = chapter.title,
        duration = measuredDurations[uri]
          ?: (chapter.durationSeconds.takeIf { it > 0 }?.let { it * 1_000L } ?: 0L),
        fileLastModified = Instant.EPOCH,
        fileSize = 0,
        markData = emptyList(),
      )
    }
    return Book(content, dataChapters)
  }

  /**
   * Records a duration measured from the real stream (mp3 header analysis at
   * playback start, or the player-reported duration) and persists it, so the
   * next assembly of the book uses the correct value instead of the
   * source-reported or placeholder one. Keyed by the full chapter uri, so
   * every source keeps its own measurements.
   *
   * [persistOverExisting]: the player-reported duration is the ground truth
   * and always overwrites; the head-probe estimate must only fill chapters
   * without a duration - a false mpeg sync in the file head used to overwrite
   * source-reported durations with garbage (a 10min chapter showing 15min)
   * on every chapter switch after a cold start.
   */
  public fun recordMeasuredDuration(
    source: String,
    bookId: String,
    chapterId: String,
    durationMs: Long,
    persistOverExisting: Boolean = false,
  ) {
    if (durationMs <= 0L) return
    val uri = OnlineUri.build(source, bookId, chapterId)
    if (measuredDurations[uri] == durationMs) return
    measuredDurations[uri] = durationMs
    _durationsVersion.value += 1
    // Memory is enough for the live player; persist off the caller thread
    // (often main) so measuring a chapter never stalls the UI.
    persistenceScope.launch {
      try {
        val _ = chapterStore.updateChapterDuration(
          key = "$source::$bookId",
          chapterId = chapterId,
          durationSeconds = (durationMs / 1_000L).toInt(),
          overwriteExisting = persistOverExisting,
        )
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w("Failed to persist measured online chapter duration: $e")
      }
    }
  }

  /**
   * The synthesized [BookContent] of an online book, or null when not one.
   * Cheaper than [book]: prepare only needs content (id, chapters ids, position),
   * so it skips building every [Chapter] row.
   */
  public suspend fun content(bookId: BookId): BookContent? {
    return assembleOnline(bookId)?.content
  }

  /**
   * Returns the url already resolved for [ref] without touching the network,
   * or null when none is cached (yet). The playback factory uses this to tell
   * whether a chapter has to be played as HLS; a miss keeps the chapter on the
   * progressive path it always used, so nothing changes for direct links.
   */
  public fun peekStreamUrl(ref: OnlineChapterRef): ResolvedStream? {
    return cachedStreamUrl(OnlineUri.build(ref.source, ref.bookId, ref.chapterId))
  }

  /**
   * Resolves a playable url for one online chapter. Runs on the playback
   * loading thread; network failures are reported through [playbackErrors]
   * and answered with null. The playback data source uses [resolveStreamForPlayback]
   * to retain structured failures instead of inventing an HTTP response.
   *
   * A url that was resolved shortly before is reused, and concurrent callers
   * for the same chapter share one in-flight resolve so a cold open does not
   * pay the download/API cost twice.
   *
   * [reportErrors] = false keeps resolution failures off [playbackErrors]:
   * background callers (the duration probe-ahead) surface no error for a
   * chapter that is not being listened to right now.
   */
  public suspend fun resolveStreamUrl(
    ref: OnlineChapterRef,
    reportErrors: Boolean = true,
  ): ResolvedStream? {
    return when (val resolution = resolveStream(ref)) {
      is StreamResolution.Success -> resolution.stream
      is StreamResolution.Failure -> {
        if (reportErrors) reportResolutionFailure(ref, resolution)
        null
      }
    }
  }

  /** Resolves the stream and reports failures to the active playback UI. */
  public suspend fun resolveStreamForPlayback(ref: OnlineChapterRef): StreamResolution {
    return resolveStream(ref).also { resolution ->
      if (resolution is StreamResolution.Failure) reportResolutionFailure(ref, resolution)
    }
  }

  /**
   * The same single-flight resolve as [resolveStreamUrl], answering with the
   * failure reason instead of null. Manual caching shows that reason; playback
   * keeps the nullable shape its callers expect.
   */
  public suspend fun resolveStreamDetail(ref: OnlineChapterRef): StreamResolution {
    return resolveStream(ref)
  }

  private suspend fun resolveStream(ref: OnlineChapterRef): StreamResolution {
    val chapterUri = OnlineUri.build(ref.source, ref.bookId, ref.chapterId)
    while (true) {
      currentCoroutineContext().ensureActive()
      cachedStreamUrl(chapterUri)?.let { return StreamResolution.Success(it) }
      val deferred = CompletableDeferred<StreamResolution>()
      val winner = inFlightResolves.putIfAbsent(chapterUri, deferred)
      if (winner != null) {
        try {
          return winner.await()
        } catch (cancelled: CancellationException) {
          // A seek can interrupt the previous loader while its replacement is waiting for the same URL.
          currentCoroutineContext().ensureActive()
          if (!winner.isCancelled) throw cancelled
          inFlightResolves.remove(chapterUri, winner)
          continue
        }
      }

      // capture after we own the slot so a concurrent invalidate that ran
      // before putIfAbsent does not make a fresh resolve look stale
      val epochAtStart = streamUrlEpoch[chapterUri] ?: 0
      val bookUri = OnlineUri.buildBookUri(ref.source, ref.bookId)
      beginResolving(bookUri)
      try {
        val resolution = resolveStreamUrlInternal(ref)
        if (resolution is StreamResolution.Success && (streamUrlEpoch[chapterUri] ?: 0) == epochAtStart) {
          // skip caching when invalidateStreamUrl raced this resolve: the url
          // may already have been rejected by the data source
          synchronized(stateLock) {
            if ((streamUrlEpoch[chapterUri] ?: 0) == epochAtStart) {
              streamUrls[chapterUri] = CachedStreamUrl(resolution.stream)
            }
          }
        }
        deferred.complete(resolution)
        return resolution
      } catch (e: CancellationException) {
        deferred.cancel(e)
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Online stream resolve failed for $chapterUri")
        val failure = StreamResolution.Failure(OnlinePlaybackErrorKind.CONTENT, e.message)
        deferred.complete(failure)
        return failure
      } finally {
        endResolving(bookUri)
        inFlightResolves.remove(chapterUri, deferred)
      }
    }
  }

  /**
   * Drops the url cached for [ref]. The data source calls this when the server
   * rejects a url: direct links are signed and expire, so the next resolve has
   * to ask the source for a fresh one.
   *
   * Always returns true so [OnlineStreamingDataSource] retries once: a resolve
   * that raced an earlier invalidate may have handed out a url without putting
   * it in the cache, and waiters of a cancelled in-flight job need the same
   * second chance as a plain cache hit.
   */
  public fun invalidateStreamUrl(ref: OnlineChapterRef): Boolean {
    val chapterUri = OnlineUri.build(ref.source, ref.bookId, ref.chapterId)
    // bump the epoch before clearing so an in-flight resolve that still holds
    // the rejected url cannot publish it back into the cache
    streamUrlEpoch.merge(chapterUri, 1) { current, _ -> current + 1 }
    // drop the slot so the retry does not await the doomed in-flight job
    inFlightResolves.remove(chapterUri)
    synchronized(stateLock) {
      streamUrls.remove(chapterUri)
    }
    return true
  }

  private fun cachedStreamUrl(chapterUri: String): ResolvedStream? {
    // a resolved url lives as long as the process does: the source may sign it
    // shorter than the user listens, and a rejected link is healed by the data
    // source dropping it and resolving once more. Expiring it on a timer only
    // made playback pay a resolve for a url it had already paid for, and made
    // the preloader refetch the same chapter every few minutes.
    return synchronized(stateLock) { streamUrls[chapterUri] }?.stream
  }

  private fun beginResolving(bookUri: String) {
    val resolving = synchronized(stateLock) {
      resolvingCounts[bookUri] = (resolvingCounts[bookUri] ?: 0) + 1
      resolvingCounts.keys.toSet()
    }
    _resolvingBooks.value = resolving
  }

  private fun endResolving(bookUri: String) {
    val resolving = synchronized(stateLock) {
      val remaining = (resolvingCounts[bookUri] ?: 1) - 1
      if (remaining <= 0) {
        resolvingCounts.remove(bookUri)
      } else {
        resolvingCounts[bookUri] = remaining
      }
      resolvingCounts.keys.toSet()
    }
    _resolvingBooks.value = resolving
  }

  private suspend fun resolveStreamUrlInternal(ref: OnlineChapterRef): StreamResolution {
    return try {
      val stream = service.resolveDirectUrl(ref.source, ref.bookId, ref.chapterId, chapterOrderOf(ref))
      // 源没抛异常、只是返回空：这时没有任何"源自己的说法"可转述，
      // detail 留空让界面用本地化的兜底文案，别拿 App 编的英文去顶替。
      if (stream == null) {
        failure(ref, OnlinePlaybackErrorKind.CONTENT, detail = null)
      } else {
        StreamResolution.Success(stream)
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: OnlineSourceException) {
      failure(
        ref,
        if (e.requiresRelogin) OnlinePlaybackErrorKind.AUTH else OnlinePlaybackErrorKind.NETWORK,
        e.message,
        httpStatusCode = e.httpStatusCode,
        retryAfterMs = e.retryAfterMs,
        isRetryable = e.isRetryable,
      )
    } catch (e: IOException) {
      failure(ref, OnlinePlaybackErrorKind.NETWORK, e.message)
    } catch (e: Exception) {
      failure(ref, OnlinePlaybackErrorKind.CONTENT, e.message)
    }
  }

  /**
   * 这一集在专辑里的序号（持久化的 [OnlineChapter.order]），查不到就返回 null。
   *
   * 源的 audio 阶段有的只认序号、不认章节 id，而它在 chapters 阶段抛出来的
   * 附加字段只活在一个进程内的 LRU 里（冷启动、大书之后就没有了），源只好
   * 自己从头一页页翻找集号 —— 第 N 集要 `ceil(N/50)` 次串行请求，预缓存整本
   * 时这个开销会乘上章节数。序号本来就跟着章节列表存在磁盘上，直接补给它。
   *
   * 章节列表在组装播放列表时已经读进 [OnlineChapterStore] 的内存缓存，这里
   * 只是一次线性扫描，不会碰磁盘。
   */
  private suspend fun chapterOrderOf(ref: OnlineChapterRef): Int? {
    return chapterFor(ref)?.order?.takeIf { it > 0 }
  }

  internal suspend fun chapterFor(ref: OnlineChapterRef): OnlineChapter? {
    val key = OnlineBookRef(ref.source, ref.bookId).key
    // 搜索直接播放时章节列表还在手上（stash 里带 inline 列表），加入书架之后
    // 书架记录只存元数据，列表在磁盘上的 [OnlineChapterStore] 里 —— 两处都看。
    val inline = assembledBooks[key]?.chapters
    val chapters = if (!inline.isNullOrEmpty()) {
      inline
    } else {
      try {
        chapterStore.chapters(key)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        return null
      }
    }
    return chapters.firstOrNull { it.id == ref.chapterId }
  }

  /** Remembers an assembled book so the resolve step can still see its title. */
  private fun rememberAssembled(
    key: String,
    book: OnlineBook,
  ) {
    if (assembledBooks.size >= STASH_CAP) {
      assembledBooks.keys.firstOrNull()?.let { assembledBooks.remove(it) }
    }
    assembledBooks[key] = book
  }

  private fun failure(
    ref: OnlineChapterRef,
    kind: OnlinePlaybackErrorKind,
    detail: String?,
    httpStatusCode: Int? = null,
    retryAfterMs: Long? = null,
    isRetryable: Boolean = kind == OnlinePlaybackErrorKind.NETWORK &&
      (httpStatusCode == null || httpStatusCode == 408 || httpStatusCode in 500..599),
  ): StreamResolution.Failure {
    Logger.w("Online playback resolution failed for $ref: $detail")
    return StreamResolution.Failure(
      kind = kind,
      detail = detail,
      httpStatusCode = httpStatusCode,
      retryAfterMs = retryAfterMs,
      isRetryable = isRetryable,
    )
  }

  /** Surfaces a resolve failure to the playback dialog, deduplicated per chapter. */
  private fun reportResolutionFailure(
    ref: OnlineChapterRef,
    failure: StreamResolution.Failure,
  ) {
    val error = OnlinePlaybackError(
      bookUri = OnlineUri.buildBookUri(ref.source, ref.bookId),
      chapterId = ref.chapterId,
      kind = failure.kind,
      detail = failure.detail,
    )
    emitPlaybackError(
      dedupeKey = "${ref.source}::${ref.bookId}::${ref.chapterId}::${failure.kind}",
      error = error,
    )
  }

  /**
   * Surfaces a failed manual "next chapter" page fetch. Automatic retries and
   * background window extension stay silent, so only the explicit next action
   * asks for this report.
   */
  private fun reportChapterWindowFailure(
    ref: OnlineChapterRef,
    detail: String?,
  ) {
    val error = OnlinePlaybackError(
      bookUri = OnlineUri.buildBookUri(ref.source, ref.bookId),
      chapterId = ref.chapterId,
      kind = OnlinePlaybackErrorKind.CONTENT,
      detail = detail,
    )
    emitPlaybackError(
      dedupeKey = "${ref.source}::${ref.bookId}::${ref.chapterId}::chapterWindow",
      error = error,
    )
  }

  private fun emitPlaybackError(
    dedupeKey: String,
    error: OnlinePlaybackError,
  ) {
    val now = SystemClock.elapsedRealtime()
    synchronized(stateLock) {
      if (dedupeKey == lastErrorKey && now - lastErrorAt < ERROR_DEDUPE_MS) return
      lastErrorKey = dedupeKey
      lastErrorAt = now
    }
    if (!_playbackErrors.tryEmit(error)) {
      Logger.w("Dropped an online playback error, the previous one is still uncollected")
    }
  }

  private data class OnlinePosition(
    val chapterId: String,
    val positionMs: Long,
  )

  private data class CachedStreamUrl(val stream: ResolvedStream)

  private class LocalBookEntry(
    val onlineBook: OnlineBook,
    val chapters: List<OnlineChapter>,
    val book: Book,
  )

  public companion object {

    /** When the position of a book was persisted last, so writes can be throttled. */
    private const val POSITION_PERSIST_INTERVAL_MS = 3_000L
    private const val ERROR_DEDUPE_MS = 30_000L

    /** Resolved urls kept for seeks; the lru drops the oldest beyond this. */
    private const val MAX_CACHED_STREAM_URLS = 16

    /** Session stash is user-tap driven; the cap only guards runaway growth. */
    private const val STASH_CAP = 64

    /** Shelf card caches; one entry per online book, evicted lru beyond this. */
    private const val LOCAL_BOOK_CACHE_SIZE = 32
  }
}
