package voice.core.playback.player

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookRepository
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlinePreloadSettings
import voice.core.playback.MemoryDataStore
import voice.core.playback.session.MediaItemProvider
import voice.core.playback.session.search.book
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class SameBookChapterCancellationRegressionTest {
  @Test
  fun normalChapterSelectionIgnoresDuplicateBookRequestWhileAssembling() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val fixture = Fixture(backgroundScope, DispatcherProvider(dispatcher, dispatcher, dispatcher), cancelFirstRead = false)
    val selected = fixture.provider.playbackItems(fixture.book)[2]

    fixture.subject.setMediaItem(selected)
    runCurrent()
    assertTrue(fixture.targetReadStarted.isCompleted)
    fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
    runCurrent()
    fixture.targetReadRelease.complete(Unit)
    runCurrent()

    assertEquals(selected.mediaId, fixture.queue.getOrNull(fixture.index)?.mediaId)
    assertEquals(1, fixture.readCount, "the duplicate book request must not restart chapter assembly")
  }

  @Test
  fun cancelledSameBookChapterMustNotClearNewChapterAssemblyMarker() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val fixture = Fixture(backgroundScope, DispatcherProvider(dispatcher, dispatcher, dispatcher), cancelFirstRead = true)
    val items = fixture.provider.playbackItems(fixture.book)
    val selected = items[2]

    fixture.subject.setMediaItem(items[1])
    runCurrent()
    assertTrue(fixture.oldReadStarted.isCompleted)

    fixture.subject.setMediaItem(selected)
    runCurrent()
    assertTrue(fixture.oldCancellationStarted.isCompleted)
    assertTrue(fixture.targetReadStarted.isCompleted, "the new chapter request has set its marker and entered assembly")

    // Hold the cancelled read's cleanup until the new request is already suspended.
    // Releasing it lets the old setBook catch run after the new marker was installed.
    fixture.oldCancellationRelease.complete(Unit)
    runCurrent()
    fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
    runCurrent()
    fixture.targetReadRelease.complete(Unit)
    runCurrent()

    assertEquals(
      selected.mediaId,
      fixture.queue.getOrNull(fixture.index)?.mediaId,
      "a stale cancellation must not let a duplicate book request replace the explicit chapter with the saved chapter",
    )
    assertEquals(2, fixture.readCount, "only the old and the explicit replacement chapter may assemble")
  }

  @Test
  fun immediateDispatcherKeepsNewChapterOwnedWhenOldCancellationCompletes() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val fixture = Fixture(
      CoroutineScope(backgroundScope.coroutineContext + dispatcher),
      DispatcherProvider(dispatcher, dispatcher, dispatcher),
      cancelFirstRead = true,
    )
    val items = fixture.provider.playbackItems(fixture.book)
    fixture.subject.setMediaItem(items[1])
    assertTrue(fixture.oldReadStarted.isCompleted)
    fixture.subject.setMediaItem(items[2])
    assertTrue(fixture.targetReadStarted.isCompleted)
    assertTrue(fixture.oldCancellationStarted.isCompleted)
    fixture.oldCancellationRelease.complete(Unit)
    fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
    fixture.targetReadRelease.complete(Unit)
    runCurrent()

    assertEquals(items[2].mediaId, fixture.queue.getOrNull(fixture.index)?.mediaId)
    assertEquals(2, fixture.readCount)
  }

  @Test
  fun stopAndClearKeepDelayedOldCancellationFromClearingRestartedRequest() = runTest {
    for (clear in listOf(false, true)) {
      val dispatcher = StandardTestDispatcher(testScheduler)
      val fixture = Fixture(backgroundScope, DispatcherProvider(dispatcher, dispatcher, dispatcher), cancelFirstRead = true)
      val items = fixture.provider.playbackItems(fixture.book)
      fixture.subject.setMediaItem(items[1])
      runCurrent()
      assertTrue(fixture.oldReadStarted.isCompleted)
      if (clear) fixture.subject.clearMediaItems() else fixture.subject.stop()
      fixture.subject.setMediaItem(items[2])
      runCurrent()
      assertTrue(fixture.oldCancellationStarted.isCompleted)
      assertTrue(fixture.targetReadStarted.isCompleted)
      fixture.oldCancellationRelease.complete(Unit)
      runCurrent()
      fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
      fixture.targetReadRelease.complete(Unit)
      runCurrent()

      assertEquals(items[2].mediaId, fixture.queue.getOrNull(fixture.index)?.mediaId, "clear=$clear")
      assertEquals(2, fixture.readCount, "clear=$clear")
    }
  }

  @Test
  fun currentRequestFailureAllowsSameBookRetry() = runTest {
    for (missing in listOf(false, true)) {
      val dispatcher = StandardTestDispatcher(testScheduler)
      val fixture = Fixture(
        backgroundScope,
        DispatcherProvider(dispatcher, dispatcher, dispatcher),
        cancelFirstRead = false,
        failFirstRead = !missing,
        missingFirstRead = missing,
      )
      val item = fixture.provider.mediaItem(fixture.book)
      fixture.subject.setMediaItem(item)
      runCurrent()
      assertEquals(1, fixture.readCount)
      assertTrue(fixture.queue.isEmpty())
      fixture.subject.setMediaItem(item)
      runCurrent()

      assertEquals(2, fixture.readCount, "missing=$missing: the same book must be allowed to retry")
      assertEquals(fixture.provider.playbackItems(fixture.book)[0].mediaId, fixture.queue.getOrNull(fixture.index)?.mediaId)
    }
  }

  private class Fixture(
    scope: CoroutineScope,
    dispatchers: DispatcherProvider,
    cancelFirstRead: Boolean,
    failFirstRead: Boolean = false,
    missingFirstRead: Boolean = false,
  ) {
    val book: Book = book(
      id = BookId("file:///round7/same-book"),
      chapters = (1..3).map { number ->
        Chapter(
          id = ChapterId("file:///round7/chapter-$number.wav"),
          name = "$number",
          duration = 180_000,
          fileLastModified = Instant.EPOCH,
          fileSize = 0,
          markData = emptyList(),
        )
      },
    )
    val oldReadStarted = CompletableDeferred<Unit>()
    val oldCancellationStarted = CompletableDeferred<Unit>()
    val oldCancellationRelease = CompletableDeferred<Unit>()
    val targetReadStarted = CompletableDeferred<Unit>()
    val targetReadRelease = CompletableDeferred<Unit>()
    var readCount = 0
    val queue = mutableListOf<MediaItem>()
    var index = 0
    private val delegate = mockk<Player>(relaxed = true) {
      every { currentMediaItemIndex } answers { index }
      every { currentMediaItem } answers { queue.getOrNull(index) }
      every { mediaItemCount } answers { queue.size }
      every { playWhenReady } returns false
      every { setMediaItems(any<List<MediaItem>>(), any(), any()) } answers {
        queue.clear()
        queue.addAll(firstArg<List<MediaItem>>())
        index = secondArg()
      }
      every { addMediaItems(any<Int>(), any<List<MediaItem>>()) } answers {
        val _ = queue.addAll(firstArg(), secondArg())
      }
    }
    private val repo = mockk<BookRepository>(relaxed = true) {
      coEvery { get(book.id) } coAnswers {
        val read = ++readCount
        if (read == 1 && failFirstRead) throw CancellationException("controlled assembly cancellation")
        if (read == 1 && missingFirstRead) return@coAnswers null
        if (cancelFirstRead && read == 1) {
          oldReadStarted.complete(Unit)
          try {
            awaitCancellation()
          } finally {
            withContext(NonCancellable) {
              oldCancellationStarted.complete(Unit)
              oldCancellationRelease.await()
            }
          }
        }
        if (read == if (cancelFirstRead) 2 else 1) {
          targetReadStarted.complete(Unit)
          targetReadRelease.await()
        }
        book
      }
    }
    private val catalog = mockk<OnlinePlaybackCatalog>(relaxed = true) {
      every { sessionResets } returns MutableSharedFlow<String>()
      every { isOnlineBookId(any()) } returns false
      coEvery { book(any()) } returns null
    }
    val provider = MediaItemProvider(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    val subject = VoicePlayer(
      player = delegate,
      repo = repo,
      currentBookStoreId = MemoryDataStore<BookId?>(book.id),
      playbackModes = MemoryDataStore(emptyMap<String, Int>()),
      seekTimeStore = MemoryDataStore(2),
      btSkipToChapterStore = MemoryDataStore(true),
      autoRewindAmountStore = MemoryDataStore(0),
      mediaItemProvider = provider,
      onlinePlaybackCatalog = catalog,
      onlineChapterPrefetcher = mockk(relaxed = true),
      onlinePreloadSettingsStore = MemoryDataStore(OnlinePreloadSettings.Default.copy(enabled = false)),
      scope = scope,
      volumeGain = mockk(relaxed = true),
      sleepTimer = mockk(relaxed = true),
      analytics = mockk(relaxed = true),
      dispatcherProvider = dispatchers,
    )
  }
}
