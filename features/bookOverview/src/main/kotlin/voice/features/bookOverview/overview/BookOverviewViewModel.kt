package voice.features.bookOverview.overview

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import voice.core.cloudDrive.CloudDriveEntry
import voice.core.cloudDrive.CloudDriveIndexedFolder
import voice.core.cloudDrive.CloudDriveLibrary
import voice.core.cloudDrive.CloudDriveMapping
import voice.core.common.AppInfoProvider
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.GridMode
import voice.core.data.KioskModeDemoData
import voice.core.data.PlaybackPosition
import voice.core.data.repo.BookRepository
import voice.core.data.repo.internals.dao.RecentBookSearchDao
import voice.core.data.store.CurrentBookStore
import voice.core.data.store.DiscoverHintShownStore
import voice.core.data.store.DiscoverPageStore
import voice.core.data.store.GridModeStore
import voice.core.data.store.PlayButtonLongPressHintStore
import voice.core.data.withoutAudioFileExtension
import voice.core.featureflag.ExperimentalPlaybackPersistenceQualifier
import voice.core.featureflag.FeatureFlag
import voice.core.featureflag.KioskModeFeatureFlagQualifier
import voice.core.logging.api.Logger
import voice.core.online.OnlineBook
import voice.core.online.OnlineChapterStore
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineSourceBooksStore
import voice.core.online.OnlineUri
import voice.core.playback.LivePlaybackState
import voice.core.playback.PlayerController
import voice.core.playback.overlay
import voice.core.playback.playstate.PlayStateManager
import voice.core.scanner.BookScanError
import voice.core.scanner.BookScanProgress
import voice.core.scanner.DeviceHasStoragePermissionBug
import voice.core.scanner.MediaScanTrigger
import voice.core.search.BookSearch
import voice.core.ui.GridCount
import voice.core.update.AnnouncementNotifier
import voice.core.update.UpdateNotifier
import voice.core.webdav.WebDavBookSource
import voice.core.webdav.WebDavLibrary
import voice.features.bookOverview.di.BookOverviewScope
import voice.features.bookOverview.search.BookSearchFilter
import voice.features.bookOverview.search.BookSearchViewState
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

@SingleIn(BookOverviewScope::class)
@Inject
class BookOverviewViewModel(
  private val repo: BookRepository,
  private val cloudDriveLibrary: CloudDriveLibrary,
  private val webDavLibrary: WebDavLibrary,
  private val mediaScanner: MediaScanTrigger,
  private val playStateManager: PlayStateManager,
  private val playerController: PlayerController,
  private val appInfoProvider: AppInfoProvider,
  @PlayButtonLongPressHintStore
  private val playButtonLongPressHintStore: DataStore<String>,
  @CurrentBookStore
  private val currentBookStoreDataStore: DataStore<BookId?>,
  @GridModeStore
  private val gridModeStore: DataStore<GridMode>,
  @DiscoverPageStore
  private val discoverPageStore: DataStore<Boolean>,
  private val gridCount: GridCount,
  private val navigator: Navigator,
  private val recentBookSearchDao: RecentBookSearchDao,
  private val search: BookSearch,
  private val deviceHasStoragePermissionBug: DeviceHasStoragePermissionBug,
  @ExperimentalPlaybackPersistenceQualifier
  private val experimentalPlaybackPersistenceFeatureFlag: FeatureFlag<Boolean>,
  @KioskModeFeatureFlagQualifier
  private val kioskModeFeatureFlag: FeatureFlag<Boolean>,
  val updateNotifier: UpdateNotifier,
  val announcementNotifier: AnnouncementNotifier,
  @OnlineSourceBooksStore private val onlineBooksStore: DataStore<List<OnlineBook>>,
  @DiscoverHintShownStore private val discoverHintShownStore: DataStore<Boolean>,
  private val onlineChapterStore: OnlineChapterStore,
  private val onlinePlaybackCatalog: OnlinePlaybackCatalog,
  dispatcherProvider: DispatcherProvider,
) {

  private val scope = MainScope(dispatcherProvider)
  private var searchPlaybackJob: Job? = null
  private var searchActive by mutableStateOf(false)
  private var query by mutableStateOf("")
  private var searchFilter by mutableStateOf<BookSearchFilter>(BookSearchFilter.Local)
  private var searchFilterChosenByUser by mutableStateOf(false)

  fun attach() {
    mediaScanner.scan()
  }

  /** The swipe hint is one-shot: once shown, it never comes back. */
  fun onDiscoverHintShown() {
    scope.launch {
      discoverHintShownStore.updateData { true }
    }
  }

  @Composable
  internal fun state(): BookOverviewViewState {
    val kioskMode = remember { kioskModeFeatureFlag.get() }
    if (kioskMode) return kioskModeState()

    val playState = remember { playStateManager.playStateFlow }
      .collectAsState(initial = PlayStateManager.PlayState.Paused).value
    val hasStoragePermissionBug = remember { deviceHasStoragePermissionBug.hasBug }
      .collectAsState().value
    val localBooksSnapshot = remember { repo.localFlow() }
      .collectAsState<List<Book>, List<Book>?>(initial = null).value
    val storedOnlineBooks = remember { onlineBooksStore.data }
      .collectAsState<List<OnlineBook>, List<OnlineBook>?>(initial = null).value
    val booksLoaded = localBooksSnapshot != null && storedOnlineBooks != null
    val cloudMappings = remember { cloudDriveLibrary.mappings().forShelf() }.collectAsState(initial = emptyList()).value
    val webDavSources = remember { webDavLibrary.bookSources().forShelf() }.collectAsState(initial = emptyList()).value
    val webDavMappings = remember(webDavSources) { webDavSources.map { it.toShelfMapping() } }
    val mappings = remember(cloudMappings, webDavMappings) { cloudMappings + webDavMappings }
    val localBooks = remember(localBooksSnapshot) { localBooksSnapshot.orEmpty().filterNot { it.id.isRemotePlaybackBook() } }
    val onlineBooks = storedOnlineBooks.orEmpty()
    // online books live in their own store; synthesize display books so they
    // show up on the shelf and open the player like any other book. The
    // chapter lists live in per-book files and merge in as they load: the
    // cards appear immediately and their durations catch up right after
    val onlineChapterLists = remember { onlineChapterStore.loadedChapters }
      .collectAsState().value
    val onlineShelfBooks = remember(onlineBooks, onlineChapterLists) {
      onlineBooks.map {
        onlinePlaybackCatalog.localBook(it, onlineChapterLists[it.key].orEmpty())
      }
    }
    val onlineCovers = remember(onlineBooks) {
      onlineBooks.associate {
        BookId(OnlineUri.buildBookUri(it.source, it.bookId)) to it.cover
      }
    }
    // assembling the shelf list from the online records is not free and keeps
    // the list instance stable, so the grouping below can be memoized on it
    val books = remember(localBooks, onlineShelfBooks) {
      localBooks + onlineShelfBooks
    }
    val currentBookId = remember { currentBookStoreDataStore.data }
      .collectAsState(initial = null).value
    // null until the store answers, so a fresh install does not flash the hint
    val hintedVersion = remember { playButtonLongPressHintStore.data }
      .collectAsState(initial = null).value
    val showPlayButtonLongPressHint = hintedVersion != null &&
      hintedVersion != appInfoProvider.versionName &&
      currentBookId != null
    val scannerActive = remember { mediaScanner.scannerActive }
      .collectAsState(initial = false).value
    // the scanner reports every analyzed chapter; sampling keeps the shelf
    // from recomposing continuously while still animating the progress line.
    // The value that is already known is emitted before the first sampling
    // interval elapses, otherwise a shelf opened during an import stays
    // without its cards for one interval
    val importingBooksState = remember {
      val progress = mediaScanner.bookScanProgress
      progress
        .sample(IMPORT_PROGRESS_UPDATE_INTERVAL_MS)
        .onStart { emit(progress.value) }
    }.collectAsState(initial = emptyMap())
    val importingBooks = importingBooksState.value
    // books that could not be imported (partially): shown on their card with a
    // retry, so a failing import never stays invisible
    val scanErrorsState = remember { mediaScanner.bookScanErrors }
      .collectAsState(initial = emptyMap())
    val scanErrors = scanErrorsState.value
    // Default matches StoreModule so the shelf can paint before DataStore
    // delivers its first value instead of showing a blank Loading frame.
    val gridMode = remember { gridModeStore.data }
      .collectAsState(initial = GridMode.FOLLOW_DEVICE).value

    val discoverPageEnabled by remember { discoverPageStore.data }.collectAsState(initial = true)
    // Initialising to "already shown" avoids a flash of the hint on every cold start.
    val discoverHintShown by remember { discoverHintShownStore.data }.collectAsState(initial = true)

    val layoutMode = when (gridMode) {
      GridMode.LIST -> BookOverviewLayoutMode.List
      GridMode.GRID -> BookOverviewLayoutMode.Grid
      GridMode.FOLLOW_DEVICE -> if (gridCount.useGridAsDefault()) {
        BookOverviewLayoutMode.Grid
      } else {
        BookOverviewLayoutMode.List
      }
    }

    val bookSearchViewState = bookSearchViewState(
      layoutMode = layoutMode,
      onlineShelfBooks = onlineShelfBooks,
      onlineCovers = onlineCovers,
      webDavMappings = webDavMappings,
    )
    val experimentalPlaybackPersistence = experimentalPlaybackPersistenceFeatureFlag.get()
    val livePlaybackState: State<LivePlaybackState?> = if (experimentalPlaybackPersistence && currentBookId != null) {
      remember(currentBookId) {
        playerController.livePlaybackStateFlow(currentBookId)
      }.collectAsState(null)
    } else {
      remember { mutableStateOf(null) }
    }
    // The position of the running book arrives several times per second while
    // the book flow only emits when a position is persisted. Reading it
    // separately keeps a position tick from regrouping and re-sorting the
    // whole shelf.
    val livePosition: State<PlaybackPosition?> = if (currentBookId != null) {
      remember(currentBookId) {
        repo.positionFlow(currentBookId)
      }.collectAsState(null)
    } else {
      remember { mutableStateOf(null) }
    }
    // grouping and sorting only run when the library itself changes; the
    // position, import progress and the cover of each card are read lazily
    // through the card state
    val sortedBooks = remember(books) {
      books
        .groupBy { it.category }
        .mapValues { (category, categoryBooks) ->
          categoryBooks.sortedWith(category.comparator)
        }
        .toSortedMap()
    }
    // The lambdas read the collected states directly instead of values copied
    // into this composition: a progress or error tick then reaches the card
    // without waiting for a recomposition or emitting a whole new shelf.
    val groupedBooks = remember(sortedBooks, onlineCovers, currentBookId, livePlaybackState, livePosition) {
      sortedBooks.mapValues { (_, categoryBooks) ->
        categoryBooks.associate { book ->
          book.id to book.itemViewState(
            currentBookId = currentBookId,
            livePlaybackState = { livePlaybackState.value },
            livePosition = { livePosition.value },
            importProgress = { importingBooksState.value[book.id] },
            importError = { scanErrorsState.value[book.id] },
            coverOverride = { onlineCovers[book.id] },
          )
        }
      }
    }

    // Books the scan discovered but that are not stored yet. The set only
    // changes when a book enters or leaves it, so a progress tick does not
    // rebuild the shelf: the cards read their progress lazily below.
    val pendingBookIds = remember(groupedBooks, importingBooks, scanErrors) {
      (importingBooks.keys + scanErrors.keys).filterTo(linkedSetOf()) { bookId ->
        !bookId.isRemotePlaybackBook() && groupedBooks.values.none { it.containsKey(bookId) }
      }
    }
    // Reading the progress through the state of each placeholder keeps a tick
    // from replacing the whole shelf, and with it the folder projections built
    // on top of it.
    val pendingBookStates = remember(groupedBooks, pendingBookIds) {
      pendingBookIds.associateWith { bookId ->
        derivedStateOf {
          bookId.toPendingItemViewState(
            progress = importingBooksState.value[bookId],
            error = scanErrorsState.value[bookId],
          )
        }
      }
    }
    val booksWithPendingImports = remember(groupedBooks, pendingBookStates) {
      groupedBooks.withPendingImports(pendingBookStates)
    }

    return BookOverviewViewState(
      layoutMode = layoutMode,
      discoverPageEnabled = discoverPageEnabled,
      showDiscoverHint = discoverPageEnabled && !discoverHintShown,
      books = booksWithPendingImports,
      pendingBookIds = pendingBookIds,
      playButtonState = if (playState == PlayStateManager.PlayState.Playing) {
        BookOverviewViewState.PlayButtonState.Playing
      } else {
        BookOverviewViewState.PlayButtonState.Paused
      }.takeIf { currentBookId != null },
      cloudMappings = mappings,
      showPlayButtonLongPressHint = showPlayButtonLongPressHint,
      showSearchIcon = books.isNotEmpty() || mappings.isNotEmpty(),
      isLoading = scannerActive,
      searchActive = searchActive,
      searchViewState = bookSearchViewState,
      showStoragePermissionBugCard = hasStoragePermissionBug,
      booksLoaded = booksLoaded,
    )
  }

  @Composable
  private fun bookSearchViewState(
    layoutMode: BookOverviewLayoutMode,
    onlineShelfBooks: List<Book>,
    onlineCovers: Map<BookId, String?>,
    webDavMappings: List<CloudDriveMapping>,
  ): BookSearchViewState {
    return if (searchActive) {
      val storedLocalBooks = if (query.isNotBlank() && searchFilter == BookSearchFilter.Local) {
        remember { repo.flow() }.collectAsState<List<Book>, List<Book>?>(initial = null).value
      } else {
        null
      }
      var isRefreshingCloudFolders by remember { mutableStateOf(false) }
      LaunchedEffect(searchActive) {
        if (searchActive) {
          isRefreshingCloudFolders = true
          try {
            cloudDriveLibrary.refreshMappedFolders()
          } catch (e: java.io.IOException) {
            Logger.w(e, "Could not read mounted folders for search")
          } finally {
            isRefreshingCloudFolders = false
          }
        }
      }
      val indexedCloudFolders = remember {
        cloudDriveLibrary.indexedFolders().forShelf()
      }.collectAsState(initial = emptyList()).value
      val recentBookSearch = remember {
        recentBookSearchDao.recentBookSearches()
      }.collectAsState(initial = emptyList()).value.reversed()
      var searchBooks by remember {
        mutableStateOf(emptyList<BookOverviewItemViewState>())
      }
      var searchCloudFolders by remember {
        mutableStateOf(emptyList<CloudDriveIndexedFolder>())
      }
      LaunchedEffect(query, searchFilter, storedLocalBooks, onlineShelfBooks, onlineCovers, indexedCloudFolders, webDavMappings) {
        if (query.isNotBlank() && searchFilter == BookSearchFilter.Local) {
          val localMatches = if (storedLocalBooks != null) {
            BookSearch.filter(storedLocalBooks, query)
          } else {
            search.search(query)
          }
          // Shelved OnlineBook projections use isActive = false in OnlinePlaybackCatalog.
          val onlineShelfMatches = BookSearch.filter(onlineShelfBooks, query, includeInactive = true)
          val matchedBooks = (localMatches + onlineShelfMatches)
            .distinctBy { it.id }
            .map { it.toItemViewState(coverOverride = onlineCovers[it.id]) }
          val matchedIds = matchedBooks.mapTo(mutableSetOf()) { it.id }
          searchBooks = matchedBooks
          searchCloudFolders = webDavMappings.filter { BookSearch.matches(query, it.entry.name, "webdav") }
            .map { CloudDriveIndexedFolder(it.accountId, it.providerId, it.entry, parentName = null) } +
            indexedCloudFolders.filter { folder ->
              val folderBookId = cloudDriveLibrary.bookId(folder.accountId, folder.entry.id)
              if (folderBookId in matchedIds) return@filter false
              if (folder.parentName == null) {
                BookSearch.matches(query, folder.entry.name, *cloudProviderKeywords(folder.providerId))
              } else {
                BookSearch.matches(query, folder.entry.name)
              }
            }
        } else {
          searchBooks = emptyList()
          searchCloudFolders = emptyList()
        }
      }
      if (query.isNotBlank()) {
        BookSearchViewState.SearchResults(
          query = query,
          books = searchBooks,
          cloudFolders = searchCloudFolders,
          isLoadingLocal = isRefreshingCloudFolders,
          layoutMode = layoutMode,
          filter = searchFilter,
          filterChosenByUser = searchFilterChosenByUser,
        )
      } else {
        BookSearchViewState.EmptySearch(
          recentQueries = recentBookSearch,
          query = query,
        )
      }
    } else {
      BookSearchViewState.EmptySearch(
        recentQueries = emptyList(),
        query = query,
      )
    }
  }

  private fun kioskModeState(): BookOverviewViewState {
    return BookOverviewViewState(
      layoutMode = BookOverviewLayoutMode.List,
      books = mapOf(
        BookOverviewCategory.CURRENT to KioskModeDemoData.demoAudiobooks.associate { book ->
          book.id to mutableStateOf(
            BookOverviewItemViewState(
              name = book.title,
              author = book.author,
              cover = book.coverUrl,
              progress = book.progress / 100F,
              id = book.id,
              remainingTime = book.remaining,
            ),
          )
        },
      ),
      playButtonState = BookOverviewViewState.PlayButtonState.Paused,
      showSearchIcon = true,
      isLoading = false,
      searchActive = false,
      searchViewState = BookSearchViewState.EmptySearch(
        recentQueries = emptyList(),
        query = "",
      ),
      showStoragePermissionBugCard = false,
      showCollections = false,
    )
  }

  fun onCloudMappingClick(mapping: CloudDriveMapping) {
    onSearchActiveChange(false)
    navigator.goTo(mapping.browseDestination())
  }

  suspend fun removeCloudMapping(mapping: CloudDriveMapping) {
    if (mapping.providerId == "webdav") {
      val source = webDavLibrary.bookSources().first().firstOrNull {
        it.serverId == mapping.accountId.removePrefix("webdav:") && it.url == mapping.entry.id
      } ?: return
      webDavLibrary.removeBookSource(source)
    } else {
      cloudDriveLibrary.removeMapping(mapping.accountId, mapping.entry.id)
    }
  }

  fun onSettingsClick() {
    navigator.goTo(Destination.Settings)
  }

  fun openLatestRelease() {
    navigator.goTo(Destination.Website(UpdateNotifier.RELEASE_PAGE_URL))
  }

  fun onBookClick(id: BookId) {
    navigator.goTo(Destination.Playback(id))
  }

  /**
   * Retries the import of a book that reported an error. The scan itself works
   * on the whole library, so retrying one book re-checks the others as well -
   * which is what the user wants after a connection problem.
   */
  fun retryImport(id: BookId) {
    Logger.d("Retrying the import of $id")
    // an explicit retry must not be swallowed by the throttle that keeps the
    // shelf from re-scanning on every appearance
    mediaScanner.scan(restartIfScanning = true)
  }

  fun onSearchActiveChange(active: Boolean) {
    if (active && !searchActive) {
      query = ""
      searchFilter = BookSearchFilter.Local
      searchFilterChosenByUser = false
    }
    this.searchActive = active
  }

  fun onSearchQueryChange(query: String) {
    this.query = query
  }

  fun onSearchFilterChange(
    filter: BookSearchFilter,
    byUser: Boolean = true,
  ) {
    if (byUser) {
      searchFilterChosenByUser = true
    }
    searchFilter = filter
  }

  fun onClearSearchHistory() {
    scope.launch {
      recentBookSearchDao.clear()
    }
  }

  private fun recordSearchHistoryAndClose() {
    val trimmed = query.trim()
    if (trimmed.isNotBlank()) {
      scope.launch {
        recentBookSearchDao.add(trimmed)
      }
    }
    searchActive = false
  }

  fun onSearchBookClick(id: BookId) {
    searchPlaybackJob?.cancel()
    val token = onlinePlaybackCatalog.pendingStartToken(id)
    if (token == null) {
      recordSearchHistoryAndClose()
      navigator.goTo(Destination.Playback(id))
      return
    }
    searchPlaybackJob = scope.launch {
      var completed = false
      try {
        val book = onlinePlaybackCatalog.book(id) ?: return@launch
        if (onlinePlaybackCatalog.pendingStartToken(id) != token) return@launch
        playerController.playBook(book, autoPlay = false)
        completed = onlinePlaybackCatalog.completePendingStart(id, token)
        if (!completed) return@launch
        recordSearchHistoryAndClose()
        navigator.goTo(Destination.Playback(id))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not prepare the chapter selected from search")
      } finally {
        if (!completed) onlinePlaybackCatalog.cancelPendingStart(id, token)
      }
    }
  }

  fun onSearchCloudFolderClick(folder: CloudDriveIndexedFolder) {
    recordSearchHistoryAndClose()
    navigator.goTo(
      CloudDriveMapping(folder.accountId, folder.providerId, folder.entry).browseDestination(),
    )
  }

  fun playPause() {
    playerController.playPause()
  }

  /**
   * A long press on the play button opens the player instead of toggling it:
   * with a large library, finding the running book again is the slow part.
   */
  fun onPlayButtonLongClick() {
    scope.launch {
      val bookId = currentBookStoreDataStore.data.first() ?: return@launch
      navigator.goTo(Destination.Playback(bookId))
    }
  }

  /** Remembers that the hint was shown for this version, so it stays a one-off. */
  fun onPlayButtonLongPressHintShown() {
    scope.launch {
      playButtonLongPressHintStore.updateData { appInfoProvider.versionName }
    }
  }

  fun onPermissionBugCardClick() {
    if (Build.VERSION.SDK_INT >= 30) {
      navigator.goTo(
        Destination.Activity(
          Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            .setData("package:com.android.externalstorage".toUri()),
        ),
      )
    }
  }
}

private fun Book.itemViewState(
  currentBookId: BookId?,
  livePlaybackState: () -> LivePlaybackState?,
  livePosition: () -> PlaybackPosition?,
  importProgress: () -> BookScanProgress?,
  importError: () -> BookScanError?,
  coverOverride: () -> String?,
): State<BookOverviewItemViewState> = derivedStateOf {
  val book = if (id == currentBookId) {
    livePlaybackState()?.let { overlay(it) } ?: withLivePosition(livePosition())
  } else {
    this
  }
  book.toItemViewState(importProgress(), importError(), coverOverride())
}

/**
 * Applies a live playback position without rebuilding the book when nothing
 * changed. The position arrives several times per second for the running book
 * only; every other card keeps its book as is.
 */
private fun Book.withLivePosition(position: PlaybackPosition?): Book {
  if (position == null) return this
  val chapterChanged = content.currentChapter != position.chapterId
  // a chapter the book does not contain is dropped; a position inside the
  // current chapter needs no chapter list scan
  if (chapterChanged && position.chapterId !in content.chapters) return this
  if (!chapterChanged && content.positionInChapter == position.positionInChapter) return this
  return copy(
    content = content.copy(
      currentChapter = position.chapterId,
      positionInChapter = position.positionInChapter,
    ),
  )
}

/**
 * Cards for books that are being imported but not stored yet (no chapter was
 * analyzed so far), and for books that failed to import. They show up the
 * moment the scan discovers the book, so the shelf reflects an import
 * instantly instead of staying blank until the first chapters were parsed -
 * and a book that never made it into the library still shows up with its
 * error instead of silently vanishing again.
 */
private fun Map<BookOverviewCategory, Map<BookId, State<BookOverviewItemViewState>>>.withPendingImports(
  pending: Map<BookId, State<BookOverviewItemViewState>>,
): Map<BookOverviewCategory, Map<BookId, State<BookOverviewItemViewState>>> {
  val current = getOrDefault(BookOverviewCategory.CURRENT, emptyMap())
  if (pending.isEmpty()) {
    // Ensure BookOverviewCategory.CURRENT always exists in the map
    return if (containsKey(BookOverviewCategory.CURRENT)) {
      this
    } else {
      this + (BookOverviewCategory.CURRENT to current)
    }
  }
  // BookId is not Comparable, so sorting needs an explicit comparator
  val merged = current.plus(pending).toSortedMap(compareBy { it.value })
  return this + (BookOverviewCategory.CURRENT to merged)
}

private fun BookId.toPendingItemViewState(
  progress: BookScanProgress?,
  error: BookScanError?,
): BookOverviewItemViewState {
  // the book name isn't known before the first chapter was analyzed, so fall
  // back to the folder or file name of the book uri
  val lastSegment = value.toUri().lastPathSegment ?: value
  val name = lastSegment.substringAfterLast('/')
    .withoutAudioFileExtension()
    .ifBlank { lastSegment }
  return BookOverviewItemViewState(
    name = name,
    author = null,
    cover = null,
    progress = 0F,
    id = this,
    remainingTime = "",
    importProgress = progress,
    importError = error,
  )
}
private const val IMPORT_PROGRESS_UPDATE_INTERVAL_MS = 250L

// Keep the last good UI snapshot. A failed read must never look like a deletion to the scanner.
private fun <T> Flow<T>.forShelf(): Flow<T> = retryWhen { cause, attempt ->
  if (cause !is java.io.IOException || cause is androidx.datastore.core.CorruptionException || attempt >= 2) return@retryWhen false
  delay(500L * (attempt + 1))
  true
}.catch { cause ->
  if (cause !is java.io.IOException) throw cause
  Logger.w(cause, "Could not read remote folders for shelf")
}

private fun cloudProviderKeywords(providerId: String): Array<String> = when (providerId) {
  "quark" -> arrayOf("quark", "夸克", "夸克网盘")
  "baidu" -> arrayOf("baidu", "百度", "百度网盘")
  "tianyi" -> arrayOf("tianyi", "天翼", "天翼云盘")
  else -> arrayOf(providerId)
}

private fun BookId.isRemotePlaybackBook(): Boolean = value.startsWith("cloud://", ignoreCase = true) ||
  value.startsWith("http://", ignoreCase = true) ||
  value.startsWith("https://", ignoreCase = true)

private fun WebDavBookSource.toShelfMapping(): CloudDriveMapping = CloudDriveMapping(
  accountId = "webdav:$serverId",
  providerId = "webdav",
  entry = CloudDriveEntry(id = url, name = displayName, isDirectory = true),
)

private fun CloudDriveMapping.browseDestination(): Destination = if (providerId == "webdav") {
  Destination.WebDavBrowse(accountId.removePrefix("webdav:"), Origin.Default, folderUrl = entry.id)
} else {
  Destination.CloudDriveBrowse(accountId, Origin.Default, entry.id, entry.name)
}
