package voice.features.playbackScreen

import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Bookmark
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.PlaybackPosition
import voice.core.data.TrackSidecarReader
import voice.core.data.TrackSidecars
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookmarkRepo
import voice.core.data.sleeptimer.SleepTimerPreference
import voice.core.featureflag.MemoryFeatureFlag
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineUri
import voice.core.playback.CurrentBookResolver
import voice.core.playback.LivePlaybackState
import voice.core.playback.PlaybackMode
import voice.core.playback.PlayerController
import voice.core.playback.playstate.PlayStateManager
import voice.core.sleeptimer.SleepTimer
import voice.core.sleeptimer.SleepTimerState
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PlayerUiViewModelRegressionTest {
  @Test
  fun `missing selection exits only after preparation and seek propagation timeout`() = runTest {
    val fixture = fixture(online = false)
    val ready = CompletableDeferred<Boolean>()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      fixture.viewModel.viewState(ChapterId("https://nas.example/missing.mp3"), ready)
    }.test {
      assertEquals(null, awaitItem())
      advanceTimeBy(60.seconds)
      verify(exactly = 0) { fixture.navigator.goBack() }
      ready.complete(true)
      advanceTimeBy(11.seconds)
      verify(exactly = 1) { fixture.navigator.goBack() }
    }
  }

  @Test
  fun `failed preparation closes the waiting player immediately`() = runTest {
    val fixture = fixture(online = false)
    val ready = CompletableDeferred<Boolean>()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      fixture.viewModel.viewState(ChapterId("https://nas.example/missing.mp3"), ready)
    }.test {
      assertEquals(null, awaitItem())
      ready.complete(false)
      runCurrent()
      verify(exactly = 1) { fixture.navigator.goBack() }
    }
  }

  @Test
  fun `confirmed absence clears cached artwork but failed reads preserve it`() = runTest {
    for (missing in listOf(false, true)) {
      val cached = byteArrayOf(1, 2)
      var cleared = false
      val reader = object : TrackSidecarReader {
        override suspend fun cachedCover(
          bookId: BookId,
          chapterId: ChapterId,
        ) = cached
        override suspend fun read(
          bookId: BookId,
          chapterId: ChapterId,
        ): TrackSidecars {
          if (!missing) error("offline")
          return TrackSidecars(artworkMissing = true)
        }
        override suspend fun clearCachedCover(
          bookId: BookId,
          chapterId: ChapterId,
        ) {
          cleared = true
        }
      }
      val fixture = fixture(online = false, reader = reader)
      val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
      states.test {
        runCurrent()
        assertEquals(missing, cleared)
        assertEquals(false, states.value?.trackArtworkLoading)
        assertSame(if (missing) null else cached, states.value?.trackArtwork)
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  @Test
  fun `webdav entry ignores previous song until selection then allows normal skips`() = runTest {
    val requested = mutableListOf<ChapterId>()
    val fixture = fixture(
      online = false,
      reader = TrackSidecarReader { _, id ->
        requested.add(id)
        TrackSidecars()
      },
    )
    val selected = ChapterId("https://nas.example/music/selected.mp3")
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState(selected) }
    states.test {
      runCurrent()
      assertEquals(null, states.value)
      assertTrue(requested.isEmpty())
      val chapter = fixture.book.currentChapter.copy(id = selected)
      fixture.books.value = Book(fixture.book.content.copy(currentChapter = selected, chapters = listOf(selected)), listOf(chapter))
      runCurrent()
      assertEquals(listOf(selected), requested)
      fixture.books.value = fixture.book
      runCurrent()
      assertEquals(fixture.book.currentChapter.id, states.value?.seekTarget?.chapterId)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `identical refreshed artwork keeps the cached image request`() = runTest {
    val cached = byteArrayOf(8, 9, 10)
    val reader = object : TrackSidecarReader {
      override suspend fun cachedCover(
        bookId: BookId,
        chapterId: ChapterId,
      ) = cached
      override suspend fun read(
        bookId: BookId,
        chapterId: ChapterId,
      ) = TrackSidecars(cover = cached.copyOf())
    }
    val fixture = fixture(online = false, reader = reader)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      runCurrent()
      assertSame(cached, states.value?.trackArtwork)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `previous chapter artwork stays visible until the next image is ready`() = runTest {
    val next = CompletableDeferred<TrackSidecars>()
    val previousCover = byteArrayOf(1, 2, 3)
    val nextCover = byteArrayOf(4, 5, 6)
    val reader = TrackSidecarReader { _, id ->
      if (id.value.endsWith("one.wav")) TrackSidecars(cover = previousCover) else next.await()
    }
    val fixture = fixture(online = false, reader = reader)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      runCurrent()
      assertEquals(previousCover, states.value?.trackArtwork)
      val chapter = fixture.book.currentChapter.copy(id = voice.core.data.ChapterId("file:///pui-regression/two.wav"))
      fixture.books.value = Book(
        fixture.book.content.copy(currentChapter = chapter.id, chapters = listOf(chapter.id)),
        listOf(chapter),
      )
      runCurrent()
      assertEquals(true, states.value?.trackArtworkLoading)
      assertEquals(previousCover, states.value?.trackArtwork)
      next.complete(TrackSidecars(cover = nextCover))
      runCurrent()
      assertEquals(false, states.value?.trackArtworkLoading)
      assertEquals(nextCover, states.value?.trackArtwork)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `cached current artwork is visible while the track is being refreshed`() = runTest {
    val refresh = CompletableDeferred<TrackSidecars>()
    val cached = byteArrayOf(8, 9, 10)
    val refreshed = byteArrayOf(11, 12, 13)
    val reader = object : TrackSidecarReader {
      override suspend fun cachedCover(
        bookId: BookId,
        chapterId: voice.core.data.ChapterId,
      ): ByteArray? = cached

      override suspend fun read(
        bookId: BookId,
        chapterId: voice.core.data.ChapterId,
      ): TrackSidecars = refresh.await()
    }
    val fixture = fixture(online = false, reader = reader)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      runCurrent()
      assertEquals(false, states.value?.trackArtworkLoading)
      assertEquals(cached, states.value?.trackArtwork)
      refresh.complete(TrackSidecars(cover = refreshed))
      runCurrent()
      assertEquals(refreshed, states.value?.trackArtwork)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `save action appears for online extensions and webdav but not local or feeds`() {
    assertTrue(BookId(OnlineUri.buildBookUri("jdr:demo", "radio/1")).supportsSaveAction())
    assertEquals(false, BookId(OnlineUri.buildBookUri("RSS", "feed")).supportsSaveAction())
    assertEquals(false, BookId("content://media/audio/1").supportsSaveAction())
    assertTrue(BookId("https://nas.example/dav/music").supportsSaveAction())
    assertTrue(BookId("http://nas.example/dav/music/song.mp3").supportsSaveAction())
  }

  @Test
  fun `late artwork cannot replace the new track and missing artwork finishes loading`() = runTest {
    val delayed = CompletableDeferred<TrackSidecars>()
    val latest = byteArrayOf(2)
    val fixture = fixture(
      online = false,
      reader = TrackSidecarReader { _, id ->
        when (id.value.substringAfterLast('/')) {
          "one.wav" -> withContext(NonCancellable) { delayed.await() }
          "two.wav" -> TrackSidecars(cover = latest)
          else -> TrackSidecars()
        }
      },
    )
    fun select(file: String) {
      val chapter = fixture.book.currentChapter.copy(id = ChapterId("file:///pui-regression/$file"))
      fixture.books.value = Book(fixture.book.content.copy(currentChapter = chapter.id, chapters = listOf(chapter.id)), listOf(chapter))
    }
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      try {
        runCurrent()
        assertEquals(true, states.value?.trackArtworkLoading)
        select("two.wav")
        runCurrent()
        assertEquals(latest, states.value?.trackArtwork)
      } finally {
        delayed.complete(TrackSidecars(cover = byteArrayOf(1)))
      }
      runCurrent()
      assertEquals(latest, states.value?.trackArtwork)
      select("three.wav")
      runCurrent()
      assertEquals(false, states.value?.trackArtworkLoading)
      assertEquals(null, states.value?.trackArtwork)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `online cover remains pending until the catalog responds`() = runTest {
    val cover = CompletableDeferred<String?>()
    val fixture = fixture(online = true, onlineCoverUrl = { cover.await() })
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      runCurrent()
      assertEquals(true, states.value?.trackArtworkLoading)
      cover.complete("https://example.org/cover.jpg")
      runCurrent()
      assertEquals(false, states.value?.trackArtworkLoading)
      assertEquals("https://example.org/cover.jpg", states.value?.cover)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `PUI02 buffering with a nonempty live snapshot keeps the pause action available`(): Unit = runTest {
    val fixture = fixture(online = true)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      while (awaitItem() == null) { }
      runCurrent()
      cancelAndIgnoreRemainingEvents()
      assertEquals(false, fixture.live.value?.isPlaying, "prerequisite: actual audio is stalled")
      assertEquals(PlayStateManager.PlayState.Playing, fixture.manager.playState, "prerequisite: playback is still requested")
      assertEquals(true, states.value?.playing, "PUI02 the main button must offer pause while requested playback buffers")
    }
  }

  @Test
  fun `PUI02 resolved online buffering shows the waiting ring after its grace period`(): Unit = runTest {
    val fixture = fixture(online = true)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      while (awaitItem() == null) { }
      advanceTimeBy(800)
      runCurrent()
      cancelAndIgnoreRemainingEvents()
      assertTrue(fixture.manager.buffering, "prerequisite: buffering remains active")
      assertEquals(true, states.value?.loading, "PUI02 a nonempty stalled live snapshot must not suppress the 700ms waiting ring")
    }
  }

  @Test
  fun `PUI02 a paused online book remains a healthy no loading control`(): Unit = runTest {
    val fixture = fixture(online = true)
    fixture.manager.playState = PlayStateManager.PlayState.Paused
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      while (awaitItem() == null) { }
      advanceTimeBy(800)
      runCurrent()
      cancelAndIgnoreRemainingEvents()
      assertEquals(false, states.value?.playing)
      assertEquals(false, states.value?.loading)
    }
  }

  @Test
  fun `PUI07 quick bookmark uses the position already shown by the real view model`(): Unit = runTest {
    assertBookmarkSnapshot(experimental = false)
  }

  @Test
  fun `PUI07 experimental live overlay is a healthy bookmark position control`(): Unit = runTest {
    assertBookmarkSnapshot(experimental = true)
  }

  private suspend fun TestScope.assertBookmarkSnapshot(experimental: Boolean) {
    val fixture = fixture(online = false, experimental = experimental)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { fixture.viewModel.viewState() }
    states.test {
      var initial = awaitItem()
      while (initial?.playedTime != 12.seconds) initial = awaitItem()
      cancelAndIgnoreRemainingEvents()
      assertEquals(10_000L, fixture.book.content.positionInChapter, "prerequisite: the persisted book has not caught up")
      fixture.viewModel.onBookmarkLongClick()
      runCurrent()
      assertEquals(1, fixture.saved.size, "prerequisite: the actual quick bookmark consumer reached the repository")
      assertEquals(
        12_000L,
        fixture.saved.single().time,
        "PUI07 the bookmark snapshot must match the 12 seconds already displayed, independently of the persistence experiment",
      )
    }
  }

  private fun TestScope.fixture(
    online: Boolean,
    experimental: Boolean = false,
    reader: TrackSidecarReader = TrackSidecarReader { _, _ -> TrackSidecars() },
    onlineCoverUrl: suspend () -> String? = { null },
  ): Fixture {
    val id = BookId(if (online) OnlineUri.buildBookUri("PUIValidation", "buffer") else "file:///pui-regression/book")
    val chapter = Chapter(
      id = ChapterId(if (online) OnlineUri.build("PUIValidation", "buffer", "one") else "file:///pui-regression/one.wav"),
      name = "One",
      duration = 180_000,
      fileLastModified = Instant.EPOCH,
      fileSize = 0,
      markData = emptyList(),
    )
    val book = Book(
      BookContent(
        id, 1f, false, true, Instant.EPOCH, "PUI", "PUI regression", Instant.EPOCH,
        listOf(
          chapter.id,
        ),
        chapter.id, 10_000, null, 0f, null, null, null, null,
      ),
      listOf(chapter),
    )
    val live = MutableStateFlow<LivePlaybackState?>(LivePlaybackState(id, chapter.id, 12_000, isPlaying = !online, playbackSpeed = 1f))
    val player = mockk<PlayerController>(relaxed = true) {
      every { playbackModeFlow() } returns MutableStateFlow(PlaybackMode.Sequential)
      every { livePlaybackStateFlow(id) } returns live
      coEvery { livePlaybackState(id) } answers { live.value }
    }
    val books = MutableStateFlow(book)
    val repository = mockk<BookRepository> {
      every { flow(id) } returns books
      every { positionFlow(id) } returns MutableStateFlow<PlaybackPosition?>(PlaybackPosition(chapter.id, 12_000))
      coEvery { get(id) } returns book
    }
    val catalog = mockk<OnlinePlaybackCatalog> {
      every { isOnlineBookId(any()) } returns online
      every { playbackErrors } returns MutableSharedFlow()
      every { durationsVersion } returns MutableStateFlow(0)
      every { settingsVersion } returns MutableStateFlow(0)
      every { chapterWindowsVersion } returns MutableStateFlow(0)
      every { resolvingBooks } returns MutableStateFlow(emptySet())
      coEvery { subtitlesSupported(any()) } returns false
      coEvery { supportsChapterPaging(any()) } returns false
      coEvery { chapterCover(any(), any()) } returns null
      coEvery { book(id) } returns book
      coEvery { onlineCover(id) } coAnswers { onlineCoverUrl() }
    }
    val manager = PlayStateManager().apply {
      playState = PlayStateManager.PlayState.Playing
      buffering = online
    }
    val currentBook = MemoryDataStore<BookId?>(id)
    val flag = MemoryFeatureFlag(experimental)
    val resolver = CurrentBookResolver(repository, player, catalog, currentBook, flag)
    val saved = mutableListOf<Bookmark>()
    val bookmarks = mockk<BookmarkRepo> {
      coEvery { addBookmarkAtBookPosition(any(), any(), any()) } answers {
        val snapshot = firstArg<Book>()
        Bookmark(
          id = Bookmark.Id.random(),
          bookId = snapshot.id,
          chapterId = snapshot.content.currentChapter,
          time = snapshot.content.positionInChapter,
          title = secondArg(),
          setBySleepTimer = thirdArg(),
          addedAt = Instant.EPOCH,
        ).also { saved += it }
      }
    }
    val timer = mockk<SleepTimer> {
      every { state } returns MutableStateFlow<SleepTimerState>(SleepTimerState.Disabled)
    }
    val context = backgroundScope.coroutineContext
    val navigator = mockk<voice.navigation.Navigator>(relaxed = true)
    val subject = BookPlayViewModel(
      bookRepository = repository,
      currentBookResolver = resolver,
      player = player,
      sleepTimer = timer,
      playStateManager = manager,
      sidecarReader = reader,
      onlinePlaybackCatalog = catalog,
      currentBookStoreId = currentBook,
      navigator = navigator,
      bookmarkRepository = bookmarks,
      volumeGainFormatter = mockk(),
      batteryOptimization = mockk(),
      dispatcherProvider = DispatcherProvider(context, context, context),
      sleepTimerPreferenceStore = MemoryDataStore(SleepTimerPreference.Default),
      experimentalPlaybackPersistenceFeatureFlag = flag,
      kioskModeFeatureFlag = MemoryFeatureFlag(false),
      bookId = id,
    )
    return Fixture(subject, book, live, manager, saved, books, navigator)
  }

  private data class Fixture(
    val viewModel: BookPlayViewModel,
    val book: Book,
    val live: MutableStateFlow<LivePlaybackState?>,
    val manager: PlayStateManager,
    val saved: List<Bookmark>,
    val books: MutableStateFlow<Book>,
    val navigator: voice.navigation.Navigator,
  )
}
