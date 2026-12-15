package voice.features.playbackScreen

import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Bookmark
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.KioskModeDemoData
import voice.core.data.MarkData
import voice.core.data.PlaybackPosition
import voice.core.data.sleeptimer.SleepTimerPreference
import voice.core.featureflag.MemoryFeatureFlag
import voice.core.online.OnlineSubtitleCue
import voice.core.online.OnlineUri
import voice.core.playback.CurrentBookResolver
import voice.core.playback.LivePlaybackState
import voice.core.playback.PlaybackMode
import voice.core.playback.PlayerController
import voice.core.playback.overlay
import voice.core.playback.playstate.PlayStateManager
import voice.core.sleeptimer.SleepTimer
import voice.core.sleeptimer.SleepTimerMode
import voice.core.sleeptimer.SleepTimerMode.TimedWithDuration
import voice.core.sleeptimer.SleepTimerState
import voice.features.sleepTimer.SleepTimerViewState
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

class BookPlayViewModelTest {

  private val scope = TestScope()

  // the view model collects the online error flow forever: give it its own
  // scheduler so runTest does not see the suspended collector
  private val viewModelScope = TestScope(UnconfinedTestDispatcher())
  private val sleepTimerDataStore = MemoryDataStore(SleepTimerPreference.Default.copy(duration = 5.minutes))
  private val book = book()
  private val sleepTimer = mockk<SleepTimer> {
    val stateFlow = MutableStateFlow<SleepTimerState>(SleepTimerState.Disabled)
    every {
      state
    } returns stateFlow
    every {
      enable(any())
    } answers {
      stateFlow.value = when (val mode = firstArg<SleepTimerMode>()) {
        is TimedWithDuration -> SleepTimerState.Enabled.WithDuration(mode.duration)
        SleepTimerMode.TimedWithDefault -> SleepTimerState.Enabled.WithDuration(runBlocking { sleepTimerDataStore.data.first() }.duration)
        SleepTimerMode.EndOfChapter -> SleepTimerState.Enabled.WithEndOfChapter
      }
    }
    every {
      disable()
    } answers {
      stateFlow.value = SleepTimerState.Disabled
    }
  }

  private val playbackMode = MutableStateFlow(PlaybackMode.Sequential)
  private val player = mockk<PlayerController> {
    every { playbackModeFlow() } returns playbackMode
  }
  private val playStateManager = mockk<PlayStateManager> {
    every { playStateFlow } returns MutableStateFlow(PlayStateManager.PlayState.Paused)
  }
  private val currentBookStoreId = MemoryDataStore<BookId?>(null)
  private val currentBookResolver = mockk<CurrentBookResolver> {
    coEvery { book(book.id) } returns book
    coEvery { bookAtPlaybackPosition(book.id) } returns book
  }
  private val viewModel = BookPlayViewModel(
    bookRepository = mockk {
      coEvery { get(book.id) } returns book
      every { flow(book.id) } returns MutableStateFlow(book)
      every { positionFlow(book.id) } returns MutableStateFlow<PlaybackPosition?>(null)
    },
    currentBookResolver = currentBookResolver,
    player = player.apply {
      every { pauseIfCurrentBookDifferentFrom(book.id) } just Runs
    },
    sleepTimer = sleepTimer,
    playStateManager = playStateManager,
    sidecarReader = voice.core.data.TrackSidecarReader { _, _ -> voice.core.data.TrackSidecars() },
    onlinePlaybackCatalog = mockk {
      every { isOnlineBookId(any()) } returns false
      every { playbackErrors } returns MutableSharedFlow()
      coEvery { supportsChapterPaging(any()) } returns false
    },
    currentBookStoreId = currentBookStoreId,
    navigator = mockk(),
    bookmarkRepository = mockk {
      coEvery { addBookmarkAtBookPosition(book, any(), any()) } returns Bookmark(
        bookId = book.id,
        chapterId = book.currentChapter.id,
        addedAt = Instant.now(),
        setBySleepTimer = true,
        id = Bookmark.Id(Uuid.random()),
        time = 0L,
        title = null,
      )
    },
    volumeGainFormatter = mockk(),
    batteryOptimization = mockk(),
    sleepTimerPreferenceStore = sleepTimerDataStore,
    bookId = book.id,
    dispatcherProvider = DispatcherProvider(
      viewModelScope.coroutineContext,
      viewModelScope.coroutineContext,
      viewModelScope.coroutineContext,
    ),
    experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
    kioskModeFeatureFlag = MemoryFeatureFlag(false),
  )

  private fun viewModelFor(
    book: Book,
    books: MutableStateFlow<Book> = MutableStateFlow(book),
    reader: voice.core.data.TrackSidecarReader = voice.core.data.TrackSidecarReader { _, _ -> voice.core.data.TrackSidecars() },
  ): BookPlayViewModel = BookPlayViewModel(
    bookRepository = mockk {
      coEvery { get(book.id) } returns book
      every { flow(book.id) } returns books
      every { positionFlow(book.id) } returns MutableStateFlow<PlaybackPosition?>(null)
    },
    currentBookResolver = mockk {
      coEvery { book(book.id) } returns book
    },
    player = mockk {
      every { playbackModeFlow() } returns MutableStateFlow(PlaybackMode.Sequential)
      every { pauseIfCurrentBookDifferentFrom(book.id) } just Runs
    },
    sleepTimer = sleepTimer,
    playStateManager = playStateManager,
    sidecarReader = reader,
    onlinePlaybackCatalog = mockk {
      every { isOnlineBookId(any()) } returns false
      every { playbackErrors } returns MutableSharedFlow()
      coEvery { supportsChapterPaging(any()) } returns false
    },
    currentBookStoreId = MemoryDataStore(null),
    navigator = mockk(),
    bookmarkRepository = mockk(),
    volumeGainFormatter = mockk(),
    batteryOptimization = mockk(),
    sleepTimerPreferenceStore = sleepTimerDataStore,
    bookId = book.id,
    dispatcherProvider = DispatcherProvider(
      viewModelScope.coroutineContext,
      viewModelScope.coroutineContext,
      viewModelScope.coroutineContext,
    ),
    experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
    kioskModeFeatureFlag = MemoryFeatureFlag(false),
  )

  @Test
  fun `local track changes clear old artwork and replace lyrics`() = scope.runTest {
    val books = MutableStateFlow(book)
    val vm = viewModelFor(book, books) { _, id ->
      val first = id == book.currentChapter.id
      voice.core.data.TrackSidecars(
        cover = if (first) byteArrayOf(1) else null,
        lyrics = (if (first) "[00:01]one" else "[00:02]two").encodeToByteArray(),
      )
    }
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { vm.viewState() }.test {
      var state = awaitItem()
      while (state?.subtitles?.firstOrNull()?.text != "one") state = awaitItem()
      assertEquals(1.toByte(), state.trackArtwork?.single())
      books.value = book.copy(content = book.content.copy(currentChapter = book.chapters.first().id))
      do {
        state = awaitItem()
      } while (state?.subtitles?.firstOrNull()?.text != "two")
      assertEquals(null, state.trackArtwork)
      assertEquals(2000L, state.subtitles.single().startMs)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `playback mode follows controller independently of live persistence`() = scope.runTest {
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      var initial = awaitItem()
      while (initial == null) initial = awaitItem()
      assertEquals(PlaybackMode.Sequential, initial.playbackMode)
      playbackMode.value = PlaybackMode.Shuffle
      assertEquals(PlaybackMode.Shuffle, awaitItem()?.playbackMode)
      playbackMode.value = PlaybackMode.RepeatAll
      assertEquals(PlaybackMode.RepeatAll, awaitItem()?.playbackMode)
    }
  }

  @Test
  fun `playback mode click delegates to controller`() {
    every { player.cyclePlaybackMode() } just Runs
    viewModel.cyclePlaybackMode()
    verify { player.cyclePlaybackMode() }
  }

  @Test
  fun sleepTimerValueChanging() = scope.runTest {
    fun assertDialogSleepTime(expected: Int) {
      assertEquals(expected = BookPlayDialogViewState.SleepTimer(SleepTimerViewState(expected)), actual = viewModel.dialogState.value)
    }

    viewModel.toggleSleepTimer()
    yield()
    assertDialogSleepTime(5)

    // Picking a duration stores it, so the custom row reuses it next time.
    viewModel.onAcceptSleepTime(35)
    advanceUntilIdle()
    assertEquals(expected = 35.minutes, actual = sleepTimerDataStore.data.first().duration)
  }

  @Test
  fun sleepTimerSettingFixedValue() = scope.runTest {
    viewModel.toggleSleepTimer()
    viewModel.onAcceptSleepTime(10)
    // The picked duration is remembered so the custom row reuses it next time.
    assertEquals(expected = 10.minutes, actual = sleepTimerDataStore.data.first().duration)
    yield()
    verify(exactly = 1) {
      sleepTimer.enable(TimedWithDuration(10.minutes))
    }
  }

  @Test
  fun deactivateSleepTimer() = scope.runTest {
    viewModel.toggleSleepTimer()
    viewModel.onAcceptSleepTime(10)
    viewModel.toggleSleepTimer()
    yield()
    verifyOrder {
      sleepTimer.enable(TimedWithDuration(10.minutes))
      sleepTimer.disable()
    }
    assertIs<SleepTimerState.Disabled>(sleepTimer.state.value)
  }

  @Test
  fun onCurrentChapterClickShowsDialogWithCorrectState() = scope.runTest {
    viewModel.onCurrentChapterClick()
    yield()

    val dialogState = assertIs<BookPlayDialogViewState.SelectChapterDialog>(viewModel.dialogState.value)

    assertEquals(
      expected = listOf(
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[0].id, 0L),
          number = 1,
          name = "Chapter Start",
          active = false,
          time = "0:00",
        ),
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[0].id, 2.minutes.inWholeMilliseconds),
          number = 2,
          name = "Middle Section",
          active = false,
          time = "2:00",
        ),
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[0].id, 4.minutes.inWholeMilliseconds),
          number = 3,
          name = "Final Section",
          active = false,
          time = "4:00",
        ),
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[1].id, 0L),
          number = 4,
          name = "Chapter Start",
          active = false,
          time = "5:00",
        ),
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[1].id, 2.minutes.inWholeMilliseconds),
          number = 5,
          name = "Middle Section",
          active = true,
          time = "7:00",
        ),
        BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
          target = PlaybackSeekTarget(book.id, book.chapters[1].id, 4.minutes.inWholeMilliseconds),
          number = 6,
          name = "Final Section",
          active = false,
          time = "9:00",
        ),
      ),
      actual = dialogState.items,
    )

    assertEquals(expected = emptyList(), actual = dialogState.ranges)
  }

  @Test
  fun onCurrentChapterClickAddsRangesForLargeBooks() = scope.runTest {
    val largeBook = largeBook(chapterCount = 120, currentChapterIndex = 101)
    val largeBookViewModel = viewModelFor(largeBook)

    largeBookViewModel.onCurrentChapterClick()
    yield()

    val dialogState = assertIs<BookPlayDialogViewState.SelectChapterDialog>(largeBookViewModel.dialogState.value)
    assertEquals(expected = 3, actual = dialogState.ranges.size)

    val (first, second, third) = dialogState.ranges
    assertEquals(expected = 1, actual = first.firstNumber)
    assertEquals(expected = 50, actual = first.lastNumber)
    assertEquals(expected = 0, actual = first.startIndex)
    assertEquals(expected = false, actual = first.containsCurrent)
    assertEquals(expected = 51, actual = second.firstNumber)
    assertEquals(expected = 100, actual = second.lastNumber)
    assertEquals(expected = false, actual = second.containsCurrent)
    assertEquals(expected = 101, actual = third.firstNumber)
    assertEquals(expected = 120, actual = third.lastNumber)
    assertEquals(expected = 100, actual = third.startIndex)
    assertEquals(expected = true, actual = third.containsCurrent)
  }

  @Test
  fun onChapterClickSetsPositionAndDismissesDialog() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs

    viewModel.onCurrentChapterClick()
    yield()

    val dialog = assertIs<BookPlayDialogViewState.SelectChapterDialog>(viewModel.dialogState.value)

    viewModel.onChapterClick(dialog.items[1].target)
    yield()

    // Verify player.setPosition was called with correct parameters
    // The second mark starts at 2 minutes position in the first chapter
    verify(exactly = 1) {
      player.setPosition(
        book = book,
        chapterId = book.chapters.first().id,
        positionInChapterMs = 2.minutes.inWholeMilliseconds,
      )
    }

    assertEquals(expected = null, actual = viewModel.dialogState.value)
  }

  @Test
  fun `chapter selection follows the original mark when the window slides`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    viewModel.onCurrentChapterClick()
    yield()
    val dialog = assertIs<BookPlayDialogViewState.SelectChapterDialog>(viewModel.dialogState.value)
    val chapters = book.chapters.drop(1) + chapter()
    val shifted = Book(book.content.copy(chapters = chapters.map { it.id }), chapters)
    coEvery { currentBookResolver.book(book.id) } returns shifted

    viewModel.onChapterClick(dialog.items[5].target)
    yield()

    verify(exactly = 1) {
      player.setPosition(book = shifted, chapterId = book.chapters[1].id, positionInChapterMs = 4.minutes.inWholeMilliseconds)
    }
  }

  @Test
  fun `chapter selection ignores an evicted chapter instead of seeking to its replacement`() = scope.runTest {
    viewModel.onCurrentChapterClick()
    yield()
    val dialog = assertIs<BookPlayDialogViewState.SelectChapterDialog>(viewModel.dialogState.value)
    val chapters = book.chapters.drop(1) + chapter()
    coEvery { currentBookResolver.book(book.id) } returns Book(book.content.copy(chapters = chapters.map { it.id }), chapters)

    viewModel.onChapterClick(dialog.items[1].target)
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
    assertEquals(null, viewModel.dialogState.value)
  }

  @Test
  fun `slider seek is dropped when the live controller has changed chapter`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns LivePlaybackState(
      bookId = book.id,
      chapterId = book.chapters.first().id,
      positionMs = 500,
      isPlaying = true,
      playbackSpeed = 1F,
    )

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `slider seek is dropped when the live controller has changed mark`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns LivePlaybackState(
      bookId = book.id,
      chapterId = book.currentChapter.id,
      positionMs = 4.minutes.inWholeMilliseconds,
      isPlaying = true,
      playbackSpeed = 1F,
    )

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `slider seek retains its captured mark while the live controller matches`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns LivePlaybackState(
      bookId = book.id,
      chapterId = book.currentChapter.id,
      positionMs = book.content.positionInChapter,
      isPlaying = false,
      playbackSpeed = 1F,
    )

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 1) {
      player.setPosition(
        book = book,
        chapterId = book.currentChapter.id,
        positionInChapterMs = (2.minutes + 12.seconds).inWholeMilliseconds,
      )
    }
  }

  @Test
  fun `slider seek checks live identity after loading the book`() = scope.runTest {
    val entered = CompletableDeferred<Unit>()
    val loaded = CompletableDeferred<Unit>()
    var live = LivePlaybackState(
      bookId = book.id,
      chapterId = book.currentChapter.id,
      positionMs = book.content.positionInChapter,
      isPlaying = true,
      playbackSpeed = 1F,
    )
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { currentBookResolver.book(book.id) } coAnswers {
      val _ = entered.complete(Unit)
      loaded.await()
      book
    }
    coEvery { player.livePlaybackState() } answers { live }

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    entered.await()
    live = live.copy(chapterId = book.chapters.first().id, positionMs = 500)
    val _ = loaded.complete(Unit)
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `slider seek prepares the captured mark when playback is cold`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns null

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 1) {
      player.setPosition(
        book = book,
        chapterId = book.currentChapter.id,
        positionInChapterMs = (2.minutes + 12.seconds).inWholeMilliseconds,
      )
    }
  }

  @Test
  fun `cold slider seek is dropped when the selected book changes while metadata loads`() = scope.runTest {
    val entered = CompletableDeferred<Unit>()
    val loaded = CompletableDeferred<Book>()
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns null
    coEvery { currentBookResolver.book(book.id) } coAnswers {
      val _ = entered.complete(Unit)
      loaded.await()
    }

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    entered.await()
    currentBookStoreId.updateData { BookId("another-selected-book") }
    val _ = loaded.complete(book)
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `cold slider seek is dropped when the loaded current chapter has changed`() = scope.runTest {
    val changedBook = book.copy(content = book.content.copy(currentChapter = book.chapters.first().id))
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns null
    coEvery { currentBookResolver.book(book.id) } returns changedBook

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `cold slider seek is dropped when the loaded current mark has changed`() = scope.runTest {
    val changedBook = book.copy(content = book.content.copy(positionInChapter = 4.minutes.inWholeMilliseconds))
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns null
    coEvery { currentBookResolver.book(book.id) } returns changedBook

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `slider seek rejects another live book instead of treating it as cold playback`() = scope.runTest {
    every { player.setPosition(any(), any(), any()) } just Runs
    coEvery { player.livePlaybackState() } returns LivePlaybackState(
      bookId = BookId("another-live-book"),
      chapterId = book.currentChapter.id,
      positionMs = book.content.positionInChapter,
      isPlaying = false,
      playbackSpeed = 1F,
    )

    viewModel.seekTo(12.seconds, PlaybackSeekTarget(book.id, book.currentChapter.id, 2.minutes.inWholeMilliseconds))
    yield()

    verify(exactly = 0) { player.setPosition(any(), any(), any()) }
  }

  @Test
  fun `overlay prefers live controller position`() {
    val persistedBook = book()
    val overlaidBook = persistedBook.overlay(
      LivePlaybackState(
        bookId = persistedBook.id,
        chapterId = persistedBook.chapters.first().id,
        positionMs = 1.minutes.inWholeMilliseconds,
        isPlaying = true,
        playbackSpeed = 1F,
      ),
    )

    assertEquals(expected = persistedBook.chapters.first().id, actual = overlaidBook.currentChapter.id)
    assertEquals(expected = 1.minutes.inWholeMilliseconds, actual = overlaidBook.content.positionInChapter)
  }

  @Test
  fun `viewState prefers live playback state when feature flag is enabled`() = scope.runTest {
    val persistedBook = book()
    val livePlaybackFlow = MutableStateFlow<LivePlaybackState?>(null)
    val viewModel = viewModel(
      book = persistedBook,
      experimentalPlaybackPersistence = true,
      livePlaybackFlow = livePlaybackFlow,
      playStateFlow = MutableStateFlow(PlayStateManager.PlayState.Playing),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      assertEquals(expected = null, actual = awaitItem())
      assertEquals(expected = 30.seconds, actual = awaitItem()!!.playedTime)

      livePlaybackFlow.value = LivePlaybackState(
        bookId = persistedBook.id,
        chapterId = persistedBook.chapters.first().id,
        positionMs = 1.minutes.inWholeMilliseconds,
        isPlaying = true,
        playbackSpeed = 1F,
      )

      val state = awaitItem()!!
      assertEquals(expected = true, actual = state.playing)
      assertEquals(expected = "Chapter Start", actual = state.chapterName)
      assertEquals(expected = 1.minutes, actual = state.playedTime)
    }
  }

  @Test
  fun `viewState falls back to manager play state when live playback is unavailable`() = scope.runTest {
    val viewModel = viewModel(
      experimentalPlaybackPersistence = true,
      livePlaybackFlow = MutableStateFlow(null),
      playStateFlow = MutableStateFlow(PlayStateManager.PlayState.Playing),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      assertEquals(expected = null, actual = awaitItem())
      val state = awaitItem()!!
      assertEquals(expected = true, actual = state.playing)
      assertEquals(expected = 30.seconds, actual = state.playedTime)
    }
  }

  @Test
  fun `viewState uses currently playing demo book in kiosk mode`() = scope.runTest {
    val viewModel = viewModel(kioskMode = true)

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      val state = awaitItem()!!
      assertEquals(expected = KioskModeDemoData.currentlyPlaying.title, actual = state.title)
      assertEquals(expected = KioskModeDemoData.currentlyPlaying.chapter, actual = state.chapterName)
      assertEquals(expected = KioskModeDemoData.currentlyPlaying.coverUrl, actual = state.cover)
    }
  }

  @Test
  fun `online playback reports loading while its own stream is resolved`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      resolvingBooks = MutableStateFlow(setOf(onlineBookId.value)),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null) {
        state = awaitItem()
      }
      assertEquals(expected = true, actual = state.loading)
    }
  }

  @Test
  fun `online playback does not report loading for a resolve of another book`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      resolvingBooks = MutableStateFlow(setOf(OnlineUri.buildBookUri("A", "another"))),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null) {
        state = awaitItem()
      }
      assertEquals(expected = false, actual = state.loading)
    }
  }

  @Test
  fun `single item chapter navigation is available only for paged sources`() = scope.runTest {
    val id = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val single = largeBook(1, 0).update { it.copy(id = id) }
    for (paged in listOf(false, true)) {
      val model = onlineViewModel(id, paged = paged, bookFlow = MutableStateFlow(single))
      backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
        var state = awaitItem()
        while (state == null || (paged && !state.showPreviousNextButtons)) state = awaitItem()
        assertEquals(paged, state.showPreviousNextButtons)
        assertEquals(paged, state.chapterName != null)
      }
    }
  }

  @Test
  fun `a paused online book does not report loading while the player buffers`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      buffering = MutableStateFlow(true),
      playStateFlow = MutableStateFlow(PlayStateManager.PlayState.Paused),
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null) {
        state = awaitItem()
      }
      assertEquals(expected = false, actual = state.loading)
    }
  }

  @Test
  fun `online settings toggle updates skip silence immediately`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val settingsVersion = MutableStateFlow(0)
    // the catalog synthesizes the book from what the store holds, so after a
    // toggle the next book() call carries the new value. Before the fix the
    // view state fetched the book once and never again: the persisted toggle
    // stayed invisible until the app restarted.
    val persistedSkipSilence = MutableStateFlow(false)
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      settingsVersion = settingsVersion,
      persistedSkipSilence = persistedSkipSilence,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null || state.trackArtworkLoading) {
        state = awaitItem()
      }
      assertEquals(expected = false, actual = state.skipSilence)

      // the toggle persists the new value and bumps the version
      persistedSkipSilence.value = true
      settingsVersion.value = 1
      var updated = awaitItem()
      while (updated == null) {
        updated = awaitItem()
      }
      assertEquals(expected = true, actual = updated.skipSilence)
    }
  }

  @Test
  fun `subtitle probe exposes availability and loads cues for the current chapter`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val cues = listOf(
      OnlineSubtitleCue(startMs = 0L, endMs = 4_000L, text = "first"),
      OnlineSubtitleCue(startMs = 4_000L, endMs = 8_000L, text = "second"),
    )
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      subtitlesSupported = true,
      subtitleGate = CompletableDeferred<List<OnlineSubtitleCue>>().apply { complete(cues) },
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      // the frame after the probe flips available=true still shows the
      // remember-default empty cues: settle on the fetched result instead
      while (state == null || !state.subtitlesAvailable || state.subtitlesLoading || state.subtitles.isEmpty()) {
        state = awaitItem()
      }
      assertEquals(expected = true, actual = state.subtitlesAvailable)
      assertEquals(expected = cues, actual = state.subtitles)
      assertEquals(expected = false, actual = state.subtitlesLoading)
    }
  }

  @Test
  fun `subtitle cues report loading while the fetch is in flight`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val cues = listOf(OnlineSubtitleCue(startMs = 0L, endMs = 4_000L, text = "first"))
    val gate = CompletableDeferred<List<OnlineSubtitleCue>>()
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      subtitlesSupported = true,
      subtitleGate = gate,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null || !state.subtitlesAvailable || !state.subtitlesLoading) {
        state = awaitItem()
      }
      assertEquals(expected = true, actual = state.subtitlesLoading)
      assertEquals(expected = true, actual = state.subtitles.isEmpty())

      gate.complete(cues)
      var done = awaitItem()
      while (done == null || done.subtitlesLoading) {
        done = awaitItem()
      }
      assertEquals(expected = cues, actual = done.subtitles)
      assertEquals(expected = false, actual = done.subtitlesLoading)
    }
  }

  @Test
  fun `subtitles are refetched when the current chapter changes`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val requests = mutableListOf<ChapterId>()
    val settingsVersion = MutableStateFlow(0)
    val onlineBook = book().update { it.copy(id = onlineBookId) }
    val bookFlow = MutableStateFlow(onlineBook)
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      settingsVersion = settingsVersion,
      subtitlesSupported = true,
      subtitleRequests = requests,
      subtitleGate = CompletableDeferred(emptyList()),
      bookFlow = bookFlow,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      // wait for the first chapter's fetch to actually run (see transient
      // frame note in the probe test above)
      while (state == null || requests.isEmpty()) {
        state = awaitItem()
      }
      assertEquals(expected = listOf(onlineBook.currentChapter.id), actual = requests)

      val retargeted = bookFlow.value.update {
        it.copy(currentChapter = onlineBook.chapters.first().id)
      }
      bookFlow.value = retargeted
      settingsVersion.value = 1
      var updated = awaitItem()
      while (updated == null || !requests.contains(onlineBook.chapters.first().id)) {
        updated = awaitItem()
      }
      assertEquals(expected = false, actual = updated.subtitlesLoading)
      assertEquals(
        expected = listOf(onlineBook.currentChapter.id, onlineBook.chapters.first().id),
        actual = requests,
      )
    }
  }

  @Test
  fun `unsupported subtitle sources never fetch cues`() = scope.runTest {
    val onlineBookId = BookId(OnlineUri.buildBookUri(SOURCE, ONLINE_BOOK_ID))
    val requests = mutableListOf<ChapterId>()
    val viewModel = onlineViewModel(
      onlineBookId = onlineBookId,
      subtitleRequests = requests,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      var state = awaitItem()
      while (state == null) {
        state = awaitItem()
      }
      assertEquals(expected = false, actual = state.subtitlesAvailable)
      assertEquals(expected = true, actual = state.subtitles.isEmpty())
      assertEquals(expected = true, actual = requests.isEmpty())
    }
  }

  private fun onlineViewModel(
    onlineBookId: BookId,
    resolvingBooks: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet()),
    buffering: MutableStateFlow<Boolean> = MutableStateFlow(false),
    playStateFlow: MutableStateFlow<PlayStateManager.PlayState> = MutableStateFlow(PlayStateManager.PlayState.Paused),
    livePlaybackFlow: MutableStateFlow<LivePlaybackState?> = MutableStateFlow(null),
    settingsVersion: MutableStateFlow<Int> = MutableStateFlow(0),
    persistedSkipSilence: MutableStateFlow<Boolean> = MutableStateFlow(false),
    subtitlesSupported: Boolean = false,
    paged: Boolean = false,
    subtitleRequests: MutableList<ChapterId> = mutableListOf(),
    subtitleGate: CompletableDeferred<List<OnlineSubtitleCue>> = CompletableDeferred(emptyList()),
    bookFlow: MutableStateFlow<Book>? = null,
  ): BookPlayViewModel {
    val onlineBook = book().update { it.copy(id = onlineBookId) }
    return BookPlayViewModel(
      bookRepository = mockk(),
      currentBookResolver = mockk(),
      player = mockk {
        every { pauseIfCurrentBookDifferentFrom(onlineBookId) } just Runs
        every { livePlaybackStateFlow(onlineBookId) } returns livePlaybackFlow
        every { playbackModeFlow() } returns MutableStateFlow(PlaybackMode.Sequential)
      },
      sleepTimer = sleepTimer,
      playStateManager = mockk {
        every { this@mockk.playStateFlow } returns playStateFlow
        every { playState } returns playStateFlow.value
        every { bufferingFlow } returns buffering
      },
      sidecarReader = voice.core.data.TrackSidecarReader { _, _ -> voice.core.data.TrackSidecars() },
      onlinePlaybackCatalog = mockk {
        every { isOnlineBookId(any()) } returns true
        every { playbackErrors } returns MutableSharedFlow()
        every { durationsVersion } returns MutableStateFlow(0)
        every { this@mockk.settingsVersion } returns settingsVersion
        every { chapterWindowsVersion } returns MutableStateFlow(0)
        every { this@mockk.resolvingBooks } returns resolvingBooks
        coEvery { subtitlesSupported(any()) } returns subtitlesSupported
        coEvery { supportsChapterPaging(any()) } returns paged
        coEvery { chapterCover(any(), any()) } returns null
        coEvery { subtitles(any(), any()) } coAnswers {
          subtitleRequests += secondArg<ChapterId>()
          subtitleGate.await()
        }
        // like the real catalog, every fetch reflects the value the store holds
        coEvery { book(onlineBookId) } answers {
          val current = bookFlow?.value ?: onlineBook
          current.copy(content = current.content.copy(skipSilence = persistedSkipSilence.value))
        }
        coEvery { onlineCover(onlineBookId) } returns null
      },
      currentBookStoreId = MemoryDataStore(null),
      navigator = mockk(),
      bookmarkRepository = mockk(),
      volumeGainFormatter = mockk(),
      batteryOptimization = mockk(),
      sleepTimerPreferenceStore = sleepTimerDataStore,
      bookId = onlineBookId,
      dispatcherProvider = DispatcherProvider(
        viewModelScope.coroutineContext,
        viewModelScope.coroutineContext,
        viewModelScope.coroutineContext,
      ),
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(false),
      kioskModeFeatureFlag = MemoryFeatureFlag(false),
    )
  }

  private fun viewModel(
    book: Book = this.book,
    experimentalPlaybackPersistence: Boolean = false,
    kioskMode: Boolean = false,
    livePlaybackFlow: MutableStateFlow<LivePlaybackState?> = MutableStateFlow(null),
    playStateFlow: MutableStateFlow<PlayStateManager.PlayState> = MutableStateFlow(PlayStateManager.PlayState.Paused),
  ): BookPlayViewModel {
    return BookPlayViewModel(
      bookRepository = mockk {
        coEvery { get(book.id) } returns book
        every { flow(book.id) } returns MutableStateFlow(book)
        every { positionFlow(book.id) } returns MutableStateFlow<PlaybackPosition?>(null)
      },
      currentBookResolver = currentBookResolver,
      player = mockk {
        every { pauseIfCurrentBookDifferentFrom(book.id) } just Runs
        every { livePlaybackStateFlow(book.id) } returns livePlaybackFlow
        every { playbackModeFlow() } returns MutableStateFlow(PlaybackMode.Sequential)
      },
      sleepTimer = sleepTimer,
      playStateManager = mockk {
        every { this@mockk.playStateFlow } returns playStateFlow
        every { playState } returns playStateFlow.value
      },
      sidecarReader = voice.core.data.TrackSidecarReader { _, _ -> voice.core.data.TrackSidecars() },
      onlinePlaybackCatalog = mockk {
        every { isOnlineBookId(any()) } returns false
        every { playbackErrors } returns MutableSharedFlow()
        coEvery { supportsChapterPaging(any()) } returns false
      },
      currentBookStoreId = MemoryDataStore(null),
      navigator = mockk(),
      bookmarkRepository = mockk(),
      volumeGainFormatter = mockk(),
      batteryOptimization = mockk(),
      sleepTimerPreferenceStore = sleepTimerDataStore,
      bookId = book.id,
      dispatcherProvider = DispatcherProvider(
        viewModelScope.coroutineContext,
        viewModelScope.coroutineContext,
        viewModelScope.coroutineContext,
      ),
      experimentalPlaybackPersistenceFeatureFlag = MemoryFeatureFlag(experimentalPlaybackPersistence),
      kioskModeFeatureFlag = MemoryFeatureFlag(kioskMode),
    )
  }
}

private const val SOURCE = "A"
private const val ONLINE_BOOK_ID = "42"

private fun book(
  name: String = "TestBook",
  lastPlayedAtMillis: Long = 0L,
  addedAtMillis: Long = 0L,
): Book {
  val chapters = listOf(
    chapter(),
    chapter(),
  )
  return Book(
    content = BookContent(
      author = Uuid.random().toString(),
      name = name,
      positionInChapter = 2.5.minutes.inWholeMilliseconds,
      playbackSpeed = 1F,
      addedAt = Instant.ofEpochMilli(addedAtMillis),
      chapters = chapters.map { it.id },
      cover = null,
      currentChapter = chapters[1].id,
      isActive = true,
      lastPlayedAt = Instant.ofEpochMilli(lastPlayedAtMillis),
      skipSilence = false,
      id = BookId(Uuid.random().toString()),
      gain = 0F,
      genre = null,
      narrator = null,
      series = null,
      part = null,
    ),
    chapters = chapters,
  )
}

private fun chapter(): Chapter {
  return Chapter(
    id = ChapterId("http://${Uuid.random()}"),
    duration = 5.minutes.inWholeMilliseconds,
    fileLastModified = Instant.EPOCH,
    markData = listOf(
      MarkData(startMs = 0L, name = "Chapter Start"),
      MarkData(startMs = 2.minutes.inWholeMilliseconds, name = "Middle Section"),
      MarkData(startMs = 4.minutes.inWholeMilliseconds, name = "Final Section"),
    ),
    name = "name",
    fileSize = 0,
  )
}

private fun largeBook(
  chapterCount: Int,
  currentChapterIndex: Int,
): Book {
  val chapters = List(chapterCount) { index ->
    Chapter(
      id = ChapterId("http://chapter-$index"),
      duration = 5.minutes.inWholeMilliseconds,
      fileLastModified = Instant.EPOCH,
      markData = listOf(MarkData(startMs = 0L, name = "Chapter ${index + 1}")),
      name = "name",
      fileSize = 0,
    )
  }
  return Book(
    content = BookContent(
      author = Uuid.random().toString(),
      name = "LargeBook",
      positionInChapter = 1.minutes.inWholeMilliseconds,
      playbackSpeed = 1F,
      addedAt = Instant.EPOCH,
      chapters = chapters.map { it.id },
      cover = null,
      currentChapter = chapters[currentChapterIndex].id,
      isActive = true,
      lastPlayedAt = Instant.EPOCH,
      skipSilence = false,
      id = BookId(Uuid.random().toString()),
      gain = 0F,
      genre = null,
      narrator = null,
      series = null,
      part = null,
    ),
    chapters = chapters,
  )
}
