package voice.core.playback

import androidx.datastore.core.DataStore
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.repo.BookContentRepo
import voice.core.online.OnlinePlaybackCatalog
import voice.core.playback.session.MediaId
import voice.core.playback.session.MediaItemProvider
import kotlin.test.Test

@RunWith(AndroidJUnit4::class)
class PlayerControllerPlayPauseTest {

  private val testDispatcher = UnconfinedTestDispatcher()
  private val bookId = BookId("file:///audiobooks/current")
  private var storedBook: BookId? = bookId
  private val currentBookStore = mockk<DataStore<BookId?>> {
    every { data } answers { flowOf(storedBook) }
    coEvery { updateData(any()) } coAnswers {
      firstArg<suspend (BookId?) -> BookId?>().invoke(storedBook).also { storedBook = it }
    }
  }
  private val contentRepo = mockk<BookContentRepo>()
  private val mediaItemProvider = mockk<MediaItemProvider>()
  private val onlinePlaybackCatalog = mockk<OnlinePlaybackCatalog> {
    every { sessionResets } returns MutableSharedFlow<String>()
  }
  private val mediaController = mockk<MediaController>(relaxed = true) {
    every { playbackState } returns Player.STATE_READY
    every { playerError } returns null
    every { currentMediaItem } returns MediaItem.Builder()
      .setMediaId(
        Json.encodeToString(
          MediaId.serializer(),
          MediaId.Chapter(bookId, ChapterId("file:///audiobooks/current/chapter.mp3")),
        ),
      )
      .build()
  }

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `pause during buffering does not wait for book data or prepare`() = runTest {
    every { mediaController.playWhenReady } returns true
    every { mediaController.isPlaying } returns false
    every { mediaController.playbackState } returns Player.STATE_BUFFERING

    controller().playPause()

    assertPausedWithoutPreparation()
  }

  @Test
  fun `pause while a playlist is assembling does not prepare it again`() = runTest {
    every { mediaController.playWhenReady } returns true
    every { mediaController.isPlaying } returns false
    every { mediaController.playbackState } returns Player.STATE_IDLE

    controller().playPause()

    assertPausedWithoutPreparation()
  }

  @Test
  fun `play after a playback error prepares again instead of pausing`() = runTest {
    every { mediaController.playWhenReady } returns true
    every { mediaController.playbackState } returns Player.STATE_IDLE
    every { mediaController.playerError } returns mockk(relaxed = true)
    val content = mockk<BookContent>()
    val mediaItem = MediaItem.Builder().build()
    coEvery { contentRepo.get(bookId) } returns content
    every { mediaItemProvider.mediaItem(content) } returns mediaItem

    controller().playPause()

    verify(exactly = 1) { mediaController.setMediaItem(mediaItem) }
    verify(exactly = 1) { mediaController.prepare() }
    verify(exactly = 1) { mediaController.play() }
    verify(exactly = 0) { mediaController.pause() }
  }

  @Test
  fun `resume a ready book reuses its prepared playlist`() = runTest {
    every { mediaController.playWhenReady } returns false

    controller().playPause()

    verify(exactly = 1) { mediaController.play() }
    verify(exactly = 0) {
      mediaController.pause()
      mediaController.prepare()
      mediaController.setMediaItem(any<MediaItem>())
    }
    coVerify(exactly = 0) { contentRepo.get(any()).let { } }
  }

  @Test
  fun `resume a cold book still prepares before playing`() = runTest {
    every { mediaController.playWhenReady } returns false
    every { mediaController.currentMediaItem } returns null
    every { mediaController.playbackState } returns Player.STATE_IDLE
    val content = mockk<BookContent>()
    val mediaItem = MediaItem.Builder().build()
    coEvery { contentRepo.get(bookId) } returns content
    every { mediaItemProvider.mediaItem(content) } returns mediaItem

    controller().playPause()

    verify(exactly = 1) { mediaController.setMediaItem(mediaItem) }
    verify(exactly = 1) { mediaController.prepare() }
    verify(exactly = 1) { mediaController.play() }
    verify(exactly = 0) { mediaController.pause() }
  }

  @Test
  fun `explicit book play rebuilds same book playlist before seeking and playing`() = runTest {
    val book = selectedBook()
    val item = MediaItem.Builder().build()
    every { mediaItemProvider.mediaItem(book.content) } returns item
    every { mediaController.mediaItemCount } returns 1
    controller().playBook(book)
    io.mockk.coVerifyOrder {
      mediaController.pause()
      mediaController.clearMediaItems()
      val _ = currentBookStore.updateData(any())
      mediaController.setMediaItem(item)
      mediaController.prepare()
      mediaController.seekTo(0, 1234L)
      mediaController.play()
    }
  }

  @Test
  fun `playBook with autoPlay false prepares and seeks without starting playback`() = runTest {
    val book = selectedBook()
    val item = MediaItem.Builder().build()
    every { mediaItemProvider.mediaItem(book.content) } returns item
    every { mediaController.mediaItemCount } returns 1
    controller().playBook(book, autoPlay = false)
    io.mockk.coVerifyOrder {
      mediaController.pause()
      mediaController.clearMediaItems()
      val _ = currentBookStore.updateData(any())
      mediaController.setMediaItem(item)
      mediaController.prepare()
      mediaController.seekTo(0, 1234L)
    }
    verify(exactly = 0) { mediaController.play() }
  }

  @Test
  fun `cancelled explicit preparation cannot play later`() = runTest {
    val book = selectedBook()
    every { mediaItemProvider.mediaItem(book.content) } returns MediaItem.Builder().build()
    every { mediaController.currentMediaItem } returns null
    val subject = controller()
    val job = launch { subject.playBook(book) }
    testScheduler.runCurrent()
    job.cancel()
    job.join()
    verify(exactly = 0) { mediaController.play() }
    verify(exactly = 1) { mediaController.removeListener(any()) }
  }

  @Test
  fun `changing current book during explicit preparation cannot play stale book`() = runTest {
    val book = selectedBook()
    every { mediaItemProvider.mediaItem(book.content) } returns MediaItem.Builder().build()
    every { mediaController.mediaItemCount } returns 1
    every { mediaController.prepare() } answers {
      every { currentBookStore.data } returns flowOf(BookId("other"))
    }
    kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> { controller().playBook(book) }
    verify(exactly = 0) { mediaController.play() }
  }

  @Test
  fun `failed connection keeps old current book and player untouched`() = runTest {
    storedBook = BookId("old")
    val book = selectedBook()
    every { mediaItemProvider.mediaItem(book.content) } returns MediaItem.Builder().build()
    val subject = controller()
    coEvery { subject.awaitConnect() } returns null
    kotlin.test.assertFailsWith<IllegalStateException> { subject.playBook(book) }
    kotlin.test.assertEquals(BookId("old"), storedBook)
    verify(exactly = 0) {
      mediaController.pause()
      mediaController.clearMediaItems()
      mediaController.play()
    }
    coVerify(exactly = 0) { val _ = currentBookStore.updateData(any()) }
  }

  @Test
  fun `cancelled connection keeps old current book even when connection completes late`() = runTest {
    storedBook = BookId("old")
    val book = selectedBook()
    every { mediaItemProvider.mediaItem(book.content) } returns MediaItem.Builder().build()
    val connected = kotlinx.coroutines.CompletableDeferred<MediaController>()
    val subject = controller()
    coEvery { subject.awaitConnect() } coAnswers {
      kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { connected.await() }
    }
    val job = launch { subject.playBook(book) }
    testScheduler.runCurrent()
    job.cancel()
    val _ = connected.complete(mediaController)
    job.join()
    kotlin.test.assertEquals(BookId("old"), storedBook)
    verify(exactly = 0) {
      mediaController.pause()
      mediaController.clearMediaItems()
      mediaController.play()
    }
    coVerify(exactly = 0) { val _ = currentBookStore.updateData(any()) }
  }

  @Test
  fun `media item preparation failure preserves old current book`() = runTest {
    storedBook = BookId("old")
    val book = selectedBook()
    every { mediaItemProvider.mediaItem(book.content) } throws IllegalStateException("unavailable")
    kotlin.test.assertFailsWith<IllegalStateException> { controller().playBook(book) }
    kotlin.test.assertEquals(BookId("old"), storedBook)
    coVerify(exactly = 0) { val _ = currentBookStore.updateData(any()) }
    verify(exactly = 0) {
      mediaController.pause()
      mediaController.clearMediaItems()
    }
  }

  private fun selectedBook() = voice.core.playback.session.search.book(
    id = bookId,
    positionInChapter = 1234L,
    chapters = listOf(
      voice.core.data.Chapter(
        id = ChapterId("file:///audiobooks/current/chapter.mp3"),
        name = "Chapter",
        duration = 10_000,
        fileLastModified = java.time.Instant.EPOCH,
        markData = emptyList(),
        fileSize = 0,
      ),
    ),
  )

  private fun controller(): PlayerController {
    val controller = spyk(
      PlayerController(
        context = mockk(),
        currentBookStoreId = currentBookStore,
        playbackModes = MemoryDataStore(emptyMap<String, Int>()),
        contentRepo = contentRepo,
        mediaItemProvider = mediaItemProvider,
        onlinePlaybackCatalog = onlinePlaybackCatalog,
      ),
    )
    coEvery { controller.awaitConnect() } returns mediaController
    return controller
  }

  private fun assertPausedWithoutPreparation() {
    verify(exactly = 1) { mediaController.pause() }
    verify(exactly = 0) {
      currentBookStore.data
      mediaController.play()
      mediaController.prepare()
      mediaController.setMediaItem(any<MediaItem>())
    }
    coVerify(exactly = 0) { contentRepo.get(any()).let { } }
    coVerify(exactly = 0) { onlinePlaybackCatalog.content(any()).let { } }
  }
}
