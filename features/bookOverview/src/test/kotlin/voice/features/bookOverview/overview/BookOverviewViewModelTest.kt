@file:Suppress("ktlint:standard:max-line-length")

package voice.features.bookOverview.overview

import androidx.datastore.core.DataStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.TurbineTestContext
import app.cash.turbine.test
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.runner.RunWith
import voice.core.common.AppInfoProvider
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.GridMode
import voice.core.data.KioskModeDemoData
import voice.core.data.PlaybackPosition
import voice.core.data.repo.BookRepository
import voice.core.data.repo.internals.dao.RecentBookSearchDao
import voice.core.data.repo.isLocalBook
import voice.core.featureflag.MemoryFeatureFlag
import voice.core.online.OnlineBook
import voice.core.online.OnlineChapter
import voice.core.online.OnlineChapterStore
import voice.core.online.OnlinePlaybackCatalog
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
import voice.core.ui.UNKNOWN_TIME_LABEL
import voice.features.bookOverview.book
import voice.features.bookOverview.search.BookSearchFilter
import voice.features.bookOverview.search.BookSearchViewState
import voice.navigation.Navigator
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

// robolectric: the placeholder cards derive their name from the book uri
@RunWith(AndroidJUnit4::class)
class BookOverviewViewModelTest {

  private val testDispatcher = UnconfinedTestDispatcher()
  private val dispatcherProvider = DispatcherProvider(testDispatcher, testDispatcher, testDispatcher)
  private val onlineChapterStore = OnlineChapterStore(createTempDirectory("online-chapters").toFile())

  @Test
  fun `online books render immediately and merge their chapter durations`() = runTest {
    val onlineBook = OnlineBook(
      source = "A",
      bookId = "b1",
      title = "在线书",
      cover = "https://example.com/cover.jpg",
    )
    val onlineBookId = BookId(OnlineUri.buildBookUri(onlineBook.source, onlineBook.bookId))
    val onlineBooksStore = MemoryDataStore(listOf(onlineBook))
    val viewModel = BookOverviewViewModel(
      webDavLibrary = mockk { every { bookSources() } returns MutableStateFlow(emptyList()) },
      cloudDriveLibrary = mockk { every { mappings() } returns MutableStateFlow(emptyList()) },
      repo = mockk<BookRepository> {
        every { localFlow() } returns MutableStateFlow(emptyList())
        every { positionFlow(any()) } returns MutableStateFlow<PlaybackPosition?>(null)
      },
      mediaScanner = mockk<MediaScanTrigger> {
        every { scannerActive } returns MutableStateFlow(false)
        every { bookScanProgress } returns MutableStateFlow(emptyMap())
        every { bookScanErrors } returns MutableStateFlow(emptyMap())
        every { scan(any()) } just Runs
      },
      playStateManager = PlayStateManager(),
      updateNotifier = mockk {
        every { update } returns MutableStateFlow(null)
      },
      announcementNotifier = mockk {
        every { prompt } returns MutableStateFlow(null)
      },
      playerController = mockk<PlayerController>(),
      appInfoProvider = mockk<AppInfoProvider> { every { versionName } returns "test" },
      playButtonLongPressHintStore = MemoryDataStore("test"),
      currentBookStoreDataStore = MemoryDataStore(null),
      gridModeStore = MemoryDataStore(GridMode.LIST),
      discoverPageStore = MemoryDataStore(true),
      discoverHintShownStore = MemoryDataStore(false),
      gridCount = mockk<GridCount> {
        every { useGridAsDefault() } returns false
      },
      navigator = mockk<Navigator>(),
      recentBookSearchDao = mockk<RecentBookSearchDao> {
        every { recentBookSearches() } returns MutableStateFlow(emptyList())
      },
      search = mockk<BookSearch> {
        coEvery { search(any()) } returns emptyList()
      },
      deviceHasStoragePermissionBug = mockk<DeviceHasStoragePermissionBug> {
        every { hasBug } returns MutableStateFlow(false)
      },
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
      onlineBooksStore = onlineBooksStore,
      onlineChapterStore = onlineChapterStore,
      onlinePlaybackCatalog = OnlinePlaybackCatalog(
        mockk(),
        MemoryDataStore(listOf(onlineBook)),
        onlineChapterStore,
      ),
      kioskModeFeatureFlag = MemoryFeatureFlag(false),
      dispatcherProvider = dispatcherProvider,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      // the card is on the shelf right away - metadata and cover url first,
      // with the placeholder duration until the chapter list file arrives
      val initial = awaitStateWith(onlineBookId)
      val initialItemState = initial.books.values.firstNotNullOf { group -> group.getValue(onlineBookId) }
      assertEquals("https://example.com/cover.jpg", initialItemState.value.cover)
      assertEquals(UNKNOWN_TIME_LABEL, initialItemState.value.remainingTime)

      // Remote cover URLs are separate from the projected book and can change independently.
      val nextCover = "https://example.com/new-cover.jpg"
      onlineBooksStore.updateData { books -> books.map { it.copy(cover = nextCover) } }
      var refreshed = awaitItem().anyCard(onlineBookId)
      while (refreshed.cover != nextCover) refreshed = awaitItem().anyCard(onlineBookId)
      assertEquals(UNKNOWN_TIME_LABEL, refreshed.remainingTime)

      // Loading chapter metadata changes the library snapshot. Read the
      // updated shelf just as the UI does when its book mapping changes.
      onlineChapterStore.put(
        onlineBook.key,
        listOf(
          OnlineChapter(id = "c1", title = "第1集", durationSeconds = 3_600),
          OnlineChapter(id = "c2", title = "第2集", durationSeconds = 3_600),
        ),
      )
      onlineBooksStore.updateData { books -> books.map { it.copy(cover = "https://example.com/updated-cover.jpg") } }
      var merged = awaitItem()
      while (merged.anyCard(onlineBookId).remainingTime == UNKNOWN_TIME_LABEL ||
        merged.anyCard(onlineBookId).cover != "https://example.com/updated-cover.jpg"
      ) {
        merged = awaitItem()
      }
      assertEquals("2:00:00", merged.anyCard(onlineBookId).remainingTime)
      assertEquals("https://example.com/updated-cover.jpg", merged.anyCard(onlineBookId).cover)
    }
  }

  @Test
  fun `state updates the current book item from live playback`() = runTest {
    val currentBook = book(name = "Current", time = 1_000)
    val otherBook = book(name = "Other", time = 2_000)
    val livePlaybackFlow = MutableStateFlow<LivePlaybackState?>(null)
    val viewModel = BookOverviewViewModel(
      webDavLibrary = mockk { every { bookSources() } returns MutableStateFlow(emptyList()) },
      cloudDriveLibrary = mockk { every { mappings() } returns MutableStateFlow(emptyList()) },
      repo = mockk<BookRepository> {
        every { localFlow() } returns MutableStateFlow(listOf(currentBook, otherBook))
        every { positionFlow(any()) } returns MutableStateFlow<PlaybackPosition?>(null)
      },
      mediaScanner = mockk<MediaScanTrigger> {
        every { scannerActive } returns MutableStateFlow(false)
        every { bookScanProgress } returns MutableStateFlow(emptyMap())
        every { bookScanErrors } returns MutableStateFlow(emptyMap())
        every { scan(any()) } just Runs
      },
      playStateManager = PlayStateManager(),
      updateNotifier = mockk {
        every { update } returns MutableStateFlow(null)
      },
      announcementNotifier = mockk {
        every { prompt } returns MutableStateFlow(null)
      },
      playerController = mockk<PlayerController> {
        every { livePlaybackStateFlow(currentBook.id) } returns livePlaybackFlow
      },
      appInfoProvider = mockk<AppInfoProvider> { every { versionName } returns "test" },
      playButtonLongPressHintStore = MemoryDataStore("test"),
      currentBookStoreDataStore = MemoryDataStore(currentBook.id),
      gridModeStore = MemoryDataStore(GridMode.LIST),
      discoverPageStore = MemoryDataStore(true),
      discoverHintShownStore = MemoryDataStore(false),
      gridCount = mockk<GridCount> {
        every { useGridAsDefault() } returns false
      },
      navigator = mockk<Navigator>(),
      recentBookSearchDao = mockk<RecentBookSearchDao> {
        every { recentBookSearches() } returns MutableStateFlow(emptyList())
      },
      search = mockk<BookSearch> {
        coEvery { search(any()) } returns emptyList()
      },
      deviceHasStoragePermissionBug = mockk<DeviceHasStoragePermissionBug> {
        every { hasBug } returns MutableStateFlow(false)
      },
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(true),
      onlineBooksStore = MemoryDataStore(emptyList()),
      onlineChapterStore = onlineChapterStore,
      onlinePlaybackCatalog = OnlinePlaybackCatalog(
        mockk(),
        MemoryDataStore(emptyList()),
        onlineChapterStore,
      ),
      kioskModeFeatureFlag = MemoryFeatureFlag(false),
      dispatcherProvider = dispatcherProvider,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      var initial = awaitStateWith(currentBook.id)
      while (!initial.booksLoaded || initial.playButtonState == null) {
        initial = awaitItem()
      }
      val initialCurrentItem = initial.currentBook(currentBook.id)
      val initialOtherItem = initial.currentBook(otherBook.id)
      val initialKeys = initial.books.getValue(BookOverviewCategory.CURRENT).keys.toList()

      assertEquals(expected = currentBook.toItemViewState(), actual = initialCurrentItem)
      assertEquals(expected = otherBook.toItemViewState(), actual = initialOtherItem)

      val livePlaybackState = LivePlaybackState(
        bookId = currentBook.id,
        chapterId = currentBook.chapters.first().id,
        positionMs = 6_000,
        isPlaying = true,
        playbackSpeed = 1F,
      )
      livePlaybackFlow.value = livePlaybackState
      yield()

      assertEquals(expected = initialKeys, actual = initial.books.getValue(BookOverviewCategory.CURRENT).keys.toList())
      assertEquals(expected = currentBook.overlay(livePlaybackState).toItemViewState(), actual = initial.currentBook(currentBook.id))
      assertEquals(expected = initialOtherItem, actual = initial.currentBook(otherBook.id))
      expectNoEvents()
    }
  }

  @Test
  fun `play state changes keep the shelf and pending import mapping`() = runTest {
    val currentBook = book(name = "Current")
    val otherBook = book(name = "Other")
    val pendingBookId = BookId("content://x/Pending")
    val playStateManager = PlayStateManager()
    val viewModel = viewModel(
      books = listOf(currentBook, otherBook),
      scanErrors = mapOf(pendingBookId to BookScanError(pendingBookId, BookScanError.Kind.Unreachable)),
      playStateManager = playStateManager,
      currentBookStore = MemoryDataStore(currentBook.id),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      var initial = awaitStateWith(currentBook.id)
      while (!initial.booksLoaded || initial.playButtonState == null) {
        initial = awaitItem()
      }
      val initialCards = initial.books.getValue(BookOverviewCategory.CURRENT)
      assertEquals(true, pendingBookId in initialCards)

      playStateManager.playState = PlayStateManager.PlayState.Playing
      val playing = awaitItem()
      assertEquals(BookOverviewViewState.PlayButtonState.Playing, playing.playButtonState)
      assertSame(initial.books, playing.books)
      assertSame(initialCards.getValue(otherBook.id), playing.books.getValue(BookOverviewCategory.CURRENT).getValue(otherBook.id))
      assertSame(initialCards.getValue(pendingBookId), playing.books.getValue(BookOverviewCategory.CURRENT).getValue(pendingBookId))

      playStateManager.playState = PlayStateManager.PlayState.Paused
      val paused = awaitItem()
      assertEquals(BookOverviewViewState.PlayButtonState.Paused, paused.playButtonState)
      assertSame(initial.books, paused.books)
    }
  }

  @Test
  fun `remembered cards still update positions and import errors`() = runTest {
    val currentBook = book(name = "Current", time = 1_000)
    val otherBook = book(name = "Other", time = 2_000)
    val positions = MutableStateFlow<PlaybackPosition?>(null)
    val scanErrors = MutableStateFlow<Map<BookId, BookScanError>>(emptyMap())
    val viewModel = viewModel(
      books = listOf(currentBook, otherBook),
      currentBookStore = MemoryDataStore(currentBook.id),
      positions = positions,
      mediaScanner = mockk {
        every { scannerActive } returns MutableStateFlow(false)
        every { bookScanProgress } returns MutableStateFlow(emptyMap())
        every { bookScanErrors } returns scanErrors
      },
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      var initial = awaitStateWith(currentBook.id)
      while (!initial.booksLoaded || initial.playButtonState == null) {
        initial = awaitItem()
      }
      assertEquals(currentBook.toItemViewState(), initial.currentBook(currentBook.id))
      assertEquals(otherBook.toItemViewState(), initial.currentBook(otherBook.id))

      val error = BookScanError(otherBook.id, BookScanError.Kind.Unreachable)
      positions.value = PlaybackPosition(currentBook.content.currentChapter, 6_000)
      scanErrors.value = mapOf(otherBook.id to error)
      yield()

      val updatedBook = currentBook.update { it.copy(positionInChapter = 6_000) }
      assertEquals(updatedBook.toItemViewState(), initial.currentBook(currentBook.id))
      assertEquals(otherBook.toItemViewState(importError = error), initial.currentBook(otherBook.id))
      expectNoEvents()
    }
  }

  @Test
  fun `library changes refresh cards after the shelf mapping is remembered`() = runTest {
    val originalBook = book(name = "Original")
    val storedBooks = MutableStateFlow(listOf(originalBook))
    val viewModel = viewModel(storedBooks = storedBooks)

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      var initial = awaitStateWith(originalBook.id)
      while (!initial.booksLoaded) {
        initial = awaitItem()
      }
      assertEquals("Original", initial.currentBook(originalBook.id).name)

      val updatedBook = originalBook.update { it.copy(name = "Updated") }
      storedBooks.value = listOf(updatedBook)
      val updated = awaitItem()
      assertEquals(updatedBook.toItemViewState(), updated.currentBook(originalBook.id))
    }
  }

  @Test
  fun `state shows importing books that are not stored yet as placeholder cards`() = runTest {
    val importingBookId = BookId("content://x/凡人修仙传")
    val importProgress = BookScanProgress(
      bookId = importingBookId,
      chaptersTotal = 3,
      chaptersScanned = 1,
    )
    val viewModel = viewModel(
      books = emptyList(),
      scanProgress = mapOf(importingBookId to importProgress),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val state = awaitStateWith(importingBookId)

      // the card appears as soon as the scan discovered the book, before any
      // chapter was stored, so the shelf never stays blank during an import
      val placeholder = state.books.getValue(BookOverviewCategory.CURRENT).getValue(importingBookId).value
      assertEquals(expected = "凡人修仙传", actual = placeholder.name)
      assertEquals(expected = importProgress, actual = placeholder.importProgress)
      assertEquals(expected = 0F, actual = placeholder.progress)
    }
  }

  @Test
  fun `an import progress tick refreshes the card without rebuilding the shelf`() = runTest {
    val bookId = BookId("content://x/凡人修仙传")
    val scannerActiveFlow = MutableStateFlow(false)
    val progress = MutableStateFlow(
      mapOf(bookId to BookScanProgress(bookId = bookId, chaptersTotal = 4, chaptersScanned = 1)),
    )
    val scheduler = testScheduler
    val viewModel = viewModel(
      mediaScanner = mockk<MediaScanTrigger> {
        every { scannerActive } returns scannerActiveFlow
        every { bookScanProgress } returns progress
        every { bookScanErrors } returns MutableStateFlow(emptyMap<BookId, BookScanError>())
        every { scan(any()) } just Runs
      },
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val first = awaitStateWith(bookId)
      val shelf = first.books
      val card = shelf.getValue(BookOverviewCategory.CURRENT).getValue(bookId)
      assertTrue(bookId in first.pendingBookIds)
      assertEquals(expected = 1, actual = card.value.importProgress?.chaptersScanned)
      assertEquals(expected = 0F, actual = card.value.progress)

      progress.value = mapOf(
        bookId to BookScanProgress(bookId = bookId, chaptersTotal = 4, chaptersScanned = 3),
      )
      scheduler.advanceTimeBy(300)
      scheduler.runCurrent()
      // the card follows the scan through its own state
      assertEquals(expected = 3, actual = card.value.importProgress?.chaptersScanned)

      // a state change that is not a progress tick republishes the shelf, but it
      // is the same map the cards and the folder projections were built from
      scannerActiveFlow.value = true
      assertSame(shelf, awaitItem().books)
    }
  }

  @Test
  fun `state does not add a placeholder for books that are already stored`() = runTest {
    val storedBook = book(name = "Stored", time = 1_000)
    val importProgress = BookScanProgress(bookId = storedBook.id, chaptersTotal = 2, chaptersScanned = 1)
    val viewModel = viewModel(
      books = listOf(storedBook),
      scanProgress = mapOf(storedBook.id to importProgress),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val state = awaitStateWith(storedBook.id)

      assertEquals(expected = listOf(storedBook.id), actual = state.books.getValue(BookOverviewCategory.CURRENT).keys.toList())
      assertEquals(expected = importProgress, actual = state.currentBook(storedBook.id).importProgress)
    }
  }

  @Test
  fun `state keeps a card with its error for books that could not be imported`() = runTest {
    val failedBookId = BookId("content://x/凡人修仙传")
    val error = BookScanError(bookId = failedBookId, kind = BookScanError.Kind.Unreachable)
    val viewModel = viewModel(
      books = emptyList(),
      scanErrors = mapOf(failedBookId to error),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val state = awaitStateWith(failedBookId)

      // the import of the book failed before anything was stored: its card has
      // to stay on the shelf with the error, instead of vanishing at the end
      // of the scan and leaving the user without any hint
      val card = state.books.getValue(BookOverviewCategory.CURRENT).getValue(failedBookId).value
      assertEquals(expected = "凡人修仙传", actual = card.name)
      assertEquals(expected = error, actual = card.importError)
    }
  }

  @Test
  fun `state shows the import error of a stored book`() = runTest {
    val storedBook = book(name = "Stored", time = 1_000)
    val error = BookScanError(bookId = storedBook.id, kind = BookScanError.Kind.Unreachable)
    val viewModel = viewModel(
      books = listOf(storedBook),
      scanErrors = mapOf(storedBook.id to error),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val state = awaitStateWith(storedBook.id)

      assertEquals(expected = listOf(storedBook.id), actual = state.books.getValue(BookOverviewCategory.CURRENT).keys.toList())
      assertEquals(expected = error, actual = state.currentBook(storedBook.id).importError)
    }
  }

  @Test
  fun `retrying a failed import restarts the scan`() = runTest {
    val mediaScanner = mockk<MediaScanTrigger> {
      every { scannerActive } returns MutableStateFlow(false)
      every { bookScanProgress } returns MutableStateFlow(emptyMap())
      every { bookScanErrors } returns MutableStateFlow(emptyMap())
      every { scan(any()) } just Runs
    }
    val viewModel = viewModel(mediaScanner = mediaScanner)

    viewModel.retryImport(BookId("content://x/book"))

    // an unchanged library is only re-scanned after a while, but a retry the
    // user asked for has to start right away
    verify { mediaScanner.scan(restartIfScanning = true) }
  }

  @Test
  fun `state uses demo books in kiosk mode`() = runTest {
    val viewModel = BookOverviewViewModel(
      webDavLibrary = mockk { every { bookSources() } returns MutableStateFlow(emptyList()) },
      cloudDriveLibrary = mockk { every { mappings() } returns MutableStateFlow(emptyList()) },
      repo = mockk<BookRepository> {
        every { localFlow() } returns MutableStateFlow(emptyList())
        every { positionFlow(any()) } returns MutableStateFlow<PlaybackPosition?>(null)
      },
      mediaScanner = mockk<MediaScanTrigger> {
        every { scannerActive } returns MutableStateFlow(false)
        every { bookScanProgress } returns MutableStateFlow(emptyMap())
        every { bookScanErrors } returns MutableStateFlow(emptyMap())
        every { scan(any()) } just Runs
      },
      playStateManager = PlayStateManager(),
      updateNotifier = mockk {
        every { update } returns MutableStateFlow(null)
      },
      announcementNotifier = mockk {
        every { prompt } returns MutableStateFlow(null)
      },
      playerController = mockk(),
      appInfoProvider = mockk<AppInfoProvider> { every { versionName } returns "test" },
      playButtonLongPressHintStore = MemoryDataStore("test"),
      currentBookStoreDataStore = MemoryDataStore(null),
      gridModeStore = MemoryDataStore(GridMode.LIST),
      discoverPageStore = MemoryDataStore(true),
      discoverHintShownStore = MemoryDataStore(false),
      gridCount = mockk<GridCount> {
        every { useGridAsDefault() } returns false
      },
      navigator = mockk<Navigator>(),
      recentBookSearchDao = mockk<RecentBookSearchDao> {
        every { recentBookSearches() } returns MutableStateFlow(emptyList())
      },
      search = mockk<BookSearch> {
        coEvery { search(any()) } returns emptyList()
      },
      deviceHasStoragePermissionBug = mockk<DeviceHasStoragePermissionBug> {
        every { hasBug } returns MutableStateFlow(false)
      },
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
      onlineBooksStore = MemoryDataStore(emptyList()),
      onlineChapterStore = onlineChapterStore,
      onlinePlaybackCatalog = OnlinePlaybackCatalog(
        mockk(),
        MemoryDataStore(emptyList()),
        onlineChapterStore,
      ),
      kioskModeFeatureFlag = MemoryFeatureFlag(true),
      dispatcherProvider = dispatcherProvider,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      val state = awaitItem()
      assertEquals(
        expected = KioskModeDemoData.demoAudiobooks.map {
          it.id
        },
        actual = state.books.getValue(BookOverviewCategory.CURRENT).keys.toList(),
      )
      assertEquals(expected = "Echoes of Tomorrow", actual = state.currentBook(KioskModeDemoData.currentlyPlaying.id).name)
    }
  }

  @Test
  fun `clearing search history updates the active search`() = runTest {
    val history = MutableStateFlow(listOf("cats", "dogs"))
    val dao = mockk<RecentBookSearchDao> {
      every { recentBookSearches() } returns history
      coEvery { clear() } answers { history.value = emptyList() }
    }
    val viewModel = viewModel(recentBookSearchDao = dao)

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.state()
    }.test {
      awaitItem()
      viewModel.onSearchActiveChange(true)
      var state = awaitItem()
      while ((state.searchViewState as BookSearchViewState.EmptySearch).recentQueries.isEmpty()) {
        state = awaitItem()
      }
      val searchViewState = state.searchViewState
      assertIs<BookSearchViewState.EmptySearch>(searchViewState)
      assertEquals(listOf("dogs", "cats"), searchViewState.recentQueries)

      viewModel.onClearSearchHistory()

      val clearedState = awaitItem()
      val searchState = assertIs<BookSearchViewState.EmptySearch>(clearedState.searchViewState)
      assertEquals(emptyList(), searchState.recentQueries)
      assertEquals("", searchState.query)
      assertEquals(true, clearedState.searchActive)
      coVerify(exactly = 1) { dao.clear() }
    }
  }

  @Test
  fun `local search includes local, webdav, cloud folder, shelved online books, and mounted cloud subfolders and clears when switching to online`() =
    runTest {
      val localBook = book(name = "本地凡人录", time = 1_000).update {
        it.copy(id = BookId("content://local/fanren"))
      }
      val webdavBook = book(name = "WebDAV凡人传", time = 2_000).update {
        it.copy(id = BookId("https://dav.example.com/fanren"))
      }
      val cloudBook = book(name = "云盘凡人岩中花述", time = 3_000).update {
        it.copy(id = BookId("cloud://tianyi/tianyi:user/folder"))
      }
      val otherBook = book(name = "完全不相关", time = 4_000)
      val shelvedOnlineBook = OnlineBook(
        source = "jdr:b",
        bookId = "b1",
        title = "多人有声剧 |《凡人修仙传》忘语著 完结",
        author = "忘语",
        cover = "https://example.com/fanren.jpg",
      )
      val mountedRoot = voice.core.cloudDrive.CloudDriveIndexedFolder(
        accountId = "quark:u1",
        providerId = "quark",
        entry = voice.core.cloudDrive.CloudDriveEntry("yousheng-id", "yousheng", true),
        parentName = null,
      )
      val mountedSubfolder = voice.core.cloudDrive.CloudDriveIndexedFolder(
        accountId = "quark:u1",
        providerId = "quark",
        entry = voice.core.cloudDrive.CloudDriveEntry("nongmen-id", "农门长姐有空间", true),
        parentName = "yousheng",
      )
      val alreadyPlayedCloudFolder = voice.core.cloudDrive.CloudDriveIndexedFolder(
        accountId = "tianyi:user",
        providerId = "tianyi",
        entry = voice.core.cloudDrive.CloudDriveEntry("folder", "云盘凡人岩中花述", true),
        parentName = "yousheng",
      )
      val cloudLibrary = mockk<voice.core.cloudDrive.CloudDriveLibrary> {
        every { mappings() } returns MutableStateFlow(emptyList())
        every { indexedFolders() } returns MutableStateFlow(
          listOf(mountedRoot, mountedSubfolder, alreadyPlayedCloudFolder),
        )
        every { bookId(any(), any()) } answers {
          val account = firstArg<String>()
          val entry = secondArg<String>()
          BookId("cloud://${account.substringBefore(':')}/$account/$entry")
        }
        coEvery { refreshMappedFolders() } just Runs
      }
      val navigator = mockk<Navigator>(relaxed = true)
      val onlineBooksStore = MemoryDataStore(listOf(shelvedOnlineBook))
      val viewModel = viewModel(
        cloudLibrary = cloudLibrary,
        navigator = navigator,
        books = listOf(localBook, webdavBook, cloudBook, otherBook),
        onlineBooksStore = onlineBooksStore,
      )

      backgroundScope.launchMolecule(RecompositionMode.Immediate) {
        viewModel.state()
      }.test {
        awaitItem()
        viewModel.onSearchActiveChange(true)
        viewModel.onSearchQueryChange("凡人")
        var localResults = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        // The online shelf can answer before the full repository subscription loads.
        // Wait for stored books too, then assert the complete result set below.
        while (localResults == null || localResults.books.none { it.id == cloudBook.id }) {
          localResults = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        }

        assertEquals(BookSearchFilter.Local, localResults.filter)
        assertEquals(
          expected = setOf(
            localBook.id,
            webdavBook.id,
            cloudBook.id,
            BookId(OnlineUri.buildBookUri(shelvedOnlineBook.source, shelvedOnlineBook.bookId)),
          ),
          actual = localResults.books.mapTo(mutableSetOf()) { it.id },
        )
        assertTrue(localResults.cloudFolders.isEmpty())
        assertEquals(
          expected = "https://example.com/fanren.jpg",
          actual = localResults.books.first {
            it.id == BookId(OnlineUri.buildBookUri(shelvedOnlineBook.source, shelvedOnlineBook.bookId))
          }.cover,
        )

        viewModel.onSearchQueryChange("夸克网盘")
        var driveSearch = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        while (driveSearch == null || driveSearch.query != "夸克网盘" || driveSearch.cloudFolders.isEmpty()) {
          driveSearch = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        }
        assertEquals(listOf(mountedRoot), driveSearch.cloudFolders)

        viewModel.onSearchQueryChange("农门长姐")
        var cloudSearch = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        while (cloudSearch == null || cloudSearch.query != "农门长姐" || cloudSearch.cloudFolders != listOf(mountedSubfolder)) {
          cloudSearch = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        }
        assertEquals(listOf(mountedSubfolder), cloudSearch.cloudFolders)

        viewModel.onSearchFilterChange(BookSearchFilter.Online("B站有声"), byUser = true)
        var onlineResults = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        while (onlineResults == null ||
          onlineResults.filter != BookSearchFilter.Online("B站有声") ||
          onlineResults.books.isNotEmpty() ||
          onlineResults.cloudFolders.isNotEmpty()
        ) {
          onlineResults = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        }
        assertTrue(onlineResults.filterChosenByUser)
        assertTrue(onlineResults.books.isEmpty())
        assertTrue(onlineResults.cloudFolders.isEmpty())

        viewModel.onSearchFilterChange(BookSearchFilter.Local, byUser = true)
        var backToLocal = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        while (backToLocal == null || backToLocal.cloudFolders.isEmpty()) {
          backToLocal = awaitItem().searchViewState as? BookSearchViewState.SearchResults
        }
        assertEquals(listOf(mountedSubfolder), backToLocal.cloudFolders)

        viewModel.onSearchCloudFolderClick(mountedSubfolder)
        verify {
          navigator.goTo(
            voice.navigation.Destination.CloudDriveBrowse(
              accountId = "quark:u1",
              origin = voice.navigation.Origin.Default,
              folderId = "nongmen-id",
              folderName = "农门长姐有空间",
            ),
          )
        }
        coVerify(atLeast = 1) { cloudLibrary.refreshMappedFolders() }
        cancelAndIgnoreRemainingEvents()
      }
    }

  @Test
  fun `unreadable cloud settings leave the local shelf and search available`() = runTest {
    val failure = androidx.datastore.core.CorruptionException("bad cloud settings")
    val library = mockk<voice.core.cloudDrive.CloudDriveLibrary> {
      every { mappings() } returns kotlinx.coroutines.flow.flow { throw failure }
      every { indexedFolders() } returns kotlinx.coroutines.flow.flow { throw failure }
      coEvery { refreshMappedFolders() } throws failure
    }
    val local = book(name = "Local story")
    val model = viewModel(cloudLibrary = library, books = listOf(local))
    model.onSearchActiveChange(true)
    model.onSearchQueryChange("Local story")
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.state() }.test {
      var state = awaitItem()
      while (!state.booksLoaded ||
        (state.searchViewState as? BookSearchViewState.SearchResults)?.books?.any { it.id == local.id } != true
      ) {
        state = awaitItem()
      }
      assertTrue(state.cloudMappings.isEmpty())
      coVerify { library.refreshMappedFolders() }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `mapped folders survive an empty shelf and removal only removes the mapping`() = runTest {
    val mapping = voice.core.cloudDrive.CloudDriveMapping(
      accountId = "quark:user",
      providerId = "quark",
      entry = voice.core.cloudDrive.CloudDriveEntry("folder", "Stories", true),
    )
    val mappings = MutableStateFlow(listOf(mapping))
    val library = mockk<voice.core.cloudDrive.CloudDriveLibrary> {
      every { mappings() } returns mappings
      coEvery { removeMapping(mapping.accountId, mapping.entry.id) } answers { mappings.value = emptyList() }
    }
    val viewModel = viewModel(cloudLibrary = library)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var state = awaitItem()
      while (state.cloudMappings.isEmpty()) state = awaitItem()
      assertTrue(state.books.values.all { it.isEmpty() })
      assertTrue(state.showSearchIcon)
      assertEquals(listOf(mapping), state.cloudMappings)
      viewModel.removeCloudMapping(mapping)
      var removed = awaitItem()
      while (removed.cloudMappings.isNotEmpty()) removed = awaitItem()
      assertTrue(removed.cloudMappings.isEmpty())
      coVerify(exactly = 1) { library.removeMapping(mapping.accountId, mapping.entry.id) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `cloud playback stays playable without appearing as a loose shelf book`() = runTest {
    val cloud = book().update { it.copy(id = BookId("cloud://quark/account/folder")) }
    val viewModel = viewModel(books = listOf(cloud), currentBookStore = MemoryDataStore(cloud.id))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var state = awaitItem()
      while (!state.booksLoaded || state.playButtonState == null) state = awaitItem()
      assertTrue(state.books.values.all { it.isEmpty() })
      assertEquals(BookOverviewViewState.PlayButtonState.Paused, state.playButtonState)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `webdav sources become removable mappings and navigate to their saved roots`() = runTest {
    val source = voice.core.webdav.WebDavBookSource(
      "server",
      "https://dav.example/Stories/",
      "Stories",
      voice.core.webdav.WebDavBookSource.Mode.SingleBook,
      lastExpandedUrls = listOf("https://dav.example/Stories/old/"),
    )
    val sources = MutableStateFlow(listOf(source))
    val library = mockk<voice.core.webdav.WebDavLibrary> {
      every { bookSources() } returns sources
      coEvery { removeBookSource(source) } answers { sources.value = emptyList() }
    }
    val navigator = mockk<Navigator>(relaxed = true)
    val viewModel = viewModel(webDavLibrary = library, navigator = navigator)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var state = awaitItem()
      while (state.cloudMappings.isEmpty()) state = awaitItem()
      val mapping = state.cloudMappings.single()
      assertEquals("webdav:server", mapping.accountId)
      assertEquals("webdav", mapping.providerId)
      assertEquals(source.url, mapping.entry.id)
      assertEquals(source.displayName, mapping.entry.name)
      assertTrue(state.showSearchIcon)
      viewModel.onCloudMappingClick(mapping)
      verify { navigator.goTo(voice.navigation.Destination.WebDavBrowse("server", voice.navigation.Origin.Default, source.url)) }
      viewModel.removeCloudMapping(mapping)
      var removed = awaitItem()
      while (removed.cloudMappings.isNotEmpty()) removed = awaitItem()
      coVerify(exactly = 1) { library.removeBookSource(source) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `webdav mapping names are searchable locally without browsing children`() = runTest {
    val source = voice.core.webdav.WebDavBookSource(
      "server",
      "https://dav.example/Stories/",
      "Stories",
      voice.core.webdav.WebDavBookSource.Mode.LibraryRoot,
    )
    val library = mockk<voice.core.webdav.WebDavLibrary> {
      every { bookSources() } returns MutableStateFlow(listOf(source))
    }
    val navigator = mockk<Navigator>(relaxed = true)
    val viewModel = viewModel(webDavLibrary = library, navigator = navigator)
    viewModel.onSearchActiveChange(true)
    viewModel.onSearchQueryChange("Stories")
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var results = assertIs<BookSearchViewState.SearchResults>(awaitItem().searchViewState)
      while (results.cloudFolders.isEmpty()) results = assertIs(awaitItem().searchViewState)
      val folder = results.cloudFolders.single()
      assertEquals(source.url, folder.entry.id)
      viewModel.onSearchFilterChange(BookSearchFilter.Online("source"))
      do {
        results = assertIs(awaitItem().searchViewState)
      } while (results.filter != BookSearchFilter.Online("source") || results.cloudFolders.isNotEmpty())
      assertTrue(results.cloudFolders.isEmpty())
      viewModel.onSearchCloudFolderClick(folder)
      verify { navigator.goTo(voice.navigation.Destination.WebDavBrowse("server", voice.navigation.Origin.Default, source.url)) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `webdav playback and stale scanner placeholders stay hidden while playback remains accessible`() = runTest {
    val remote = book().update { it.copy(id = BookId("https://dav.example/Stories/")) }
    val pending = BookId("http://dav.example/Other/")
    val local = book(name = "Local")
    val navigator = mockk<Navigator>(relaxed = true)
    val viewModel = viewModel(
      books = listOf(remote, local),
      currentBookStore = MemoryDataStore(remote.id),
      navigator = navigator,
      scanErrors = mapOf(pending to BookScanError(pending, BookScanError.Kind.Unreachable)),
    )
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var state = awaitItem()
      while (!state.booksLoaded || state.playButtonState == null) state = awaitItem()
      assertEquals(setOf(local.id), state.books.values.flatMap { it.keys }.toSet())
      assertTrue(state.pendingBookIds.isEmpty())
      assertEquals(BookOverviewViewState.PlayButtonState.Paused, state.playButtonState)
      viewModel.onPlayButtonLongClick()
      verify { navigator.goTo(voice.navigation.Destination.Playback(remote.id)) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `ordinary shelf never subscribes to full library while remote playback button remains visible`() = runTest {
    val remoteId = BookId("https://dav.example/Stories/")
    val repository = mockk<BookRepository> {
      every { localFlow() } returns MutableStateFlow(emptyList())
      every { positionFlow(remoteId) } returns MutableStateFlow(null)
    }
    val playState = PlayStateManager().apply { this.playState = PlayStateManager.PlayState.Playing }
    val viewModel = viewModel(repository = repository, currentBookStore = MemoryDataStore(remoteId), playStateManager = playState)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.state() }.test {
      var state = awaitItem()
      while (!state.booksLoaded || state.playButtonState == null) state = awaitItem()
      assertTrue(state.books.values.all { it.isEmpty() })
      assertEquals(BookOverviewViewState.PlayButtonState.Playing, state.playButtonState)
      verify(exactly = 0) { val _ = repository.flow() }
      coVerify(exactly = 0) { val _ = repository.all() }
      cancelAndIgnoreRemainingEvents()
    }
  }

  private fun BookOverviewViewState.currentBook(bookId: BookId): BookOverviewItemViewState {
    return books.getValue(BookOverviewCategory.CURRENT).getValue(bookId).value
  }

  /** Card lookup independent of the category the book is currently grouped in. */
  private fun BookOverviewViewState.anyCard(bookId: BookId): BookOverviewItemViewState {
    return books.values.firstNotNullOf { it[bookId] }.value
  }

  private fun viewModel(
    webDavLibrary: voice.core.webdav.WebDavLibrary = mockk {
      every { bookSources() } returns MutableStateFlow(emptyList())
    },
    cloudLibrary: voice.core.cloudDrive.CloudDriveLibrary = mockk {
      every { mappings() } returns MutableStateFlow(emptyList())
      every { indexedFolders() } returns MutableStateFlow(emptyList())
      coEvery { refreshMappedFolders() } just Runs
    },
    navigator: Navigator = mockk(),
    books: List<Book> = emptyList(),
    // not named bookScanProgress: that would shadow the mocked property
    // inside the every block below
    scanProgress: Map<BookId, BookScanProgress> = emptyMap(),
    scanErrors: Map<BookId, BookScanError> = emptyMap(),
    mediaScanner: MediaScanTrigger? = null,
    playStateManager: PlayStateManager = PlayStateManager(),
    currentBookStore: DataStore<BookId?> = MemoryDataStore(null),
    storedBooks: Flow<List<Book>> = MutableStateFlow(books),
    repository: BookRepository? = null,
    positions: Flow<PlaybackPosition?> = MutableStateFlow(null),
    recentBookSearchDao: RecentBookSearchDao = mockk {
      every { recentBookSearches() } returns MutableStateFlow(emptyList())
      coEvery { add(any()) } just Runs
    },
    onlineBooksStore: DataStore<List<OnlineBook>> = MemoryDataStore(emptyList()),
  ): BookOverviewViewModel {
    return BookOverviewViewModel(
      webDavLibrary = webDavLibrary,
      cloudDriveLibrary = cloudLibrary,
      repo = repository ?: mockk<BookRepository> {
        every { localFlow() } returns storedBooks.map { snapshot -> snapshot.filter { it.id.isLocalBook() } }
        every { flow() } returns storedBooks
        every { positionFlow(any()) } returns positions
      },
      mediaScanner = mediaScanner ?: mockk<MediaScanTrigger> {
        every { scannerActive } returns MutableStateFlow(false)
        every { bookScanProgress } returns MutableStateFlow(scanProgress)
        every { bookScanErrors } returns MutableStateFlow(scanErrors)
        every { scan(any()) } just Runs
      },
      playStateManager = playStateManager,
      updateNotifier = mockk {
        every { update } returns MutableStateFlow(null)
      },
      announcementNotifier = mockk {
        every { prompt } returns MutableStateFlow(null)
      },
      playerController = mockk(),
      appInfoProvider = mockk<AppInfoProvider> { every { versionName } returns "test" },
      playButtonLongPressHintStore = MemoryDataStore("test"),
      currentBookStoreDataStore = currentBookStore,
      gridModeStore = MemoryDataStore(GridMode.LIST),
      discoverPageStore = MemoryDataStore(true),
      discoverHintShownStore = MemoryDataStore(false),
      gridCount = mockk<GridCount> {
        every { useGridAsDefault() } returns false
      },
      navigator = navigator,
      recentBookSearchDao = recentBookSearchDao,
      search = mockk<BookSearch> {
        coEvery { search(any()) } returns emptyList()
      },
      deviceHasStoragePermissionBug = mockk<DeviceHasStoragePermissionBug> {
        every { hasBug } returns MutableStateFlow(false)
      },
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
      onlineBooksStore = onlineBooksStore,
      onlineChapterStore = onlineChapterStore,
      onlinePlaybackCatalog = OnlinePlaybackCatalog(
        mockk(),
        onlineBooksStore,
        onlineChapterStore,
      ),
      kioskModeFeatureFlag = MemoryFeatureFlag(false),
      dispatcherProvider = dispatcherProvider,
    )
  }
}

/**
 * The shelf no longer starts with a Loading frame, so the first items can still
 * be assembled from a book list that does not contain the book under test yet.
 * Waits until [bookId] actually shows up on the shelf.
 */
private suspend fun TurbineTestContext<BookOverviewViewState>.awaitStateWith(bookId: BookId): BookOverviewViewState {
  var state = awaitItem()
  while (state.books.values.none { group -> bookId in group }) {
    state = awaitItem()
  }
  return state
}

private class MemoryDataStore<T>(initial: T) : DataStore<T> {

  private val value = MutableStateFlow(initial)

  override val data: Flow<T> get() = value

  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    return value.updateAndGet { transform(it) }
  }
}
