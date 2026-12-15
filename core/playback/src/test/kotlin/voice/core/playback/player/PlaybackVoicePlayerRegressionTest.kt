package voice.core.playback.player

import androidx.datastore.core.DataStore
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import voice.core.online.OnlineUri
import voice.core.online.ResolvedStream
import voice.core.playback.MemoryDataStore
import voice.core.playback.session.MediaItemProvider
import voice.core.playback.session.search.book
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class PlaybackVoicePlayerRegressionTest {
  @Test
  fun `PB04 a playable chapter mark installs its book and target position`() = runTest {
    val fixture = fixture()
    val selected = fixture.provider.playbackItems(fixture.book)[1]
    fixture.subject.setMediaItem(selected)
    fixture.subject.prepare()
    runCurrent()

    assertEquals(
      selected.mediaId,
      fixture.queue.getOrNull(fixture.index)?.mediaId,
      "a chapter returned as playable by the library must be accepted by the playback implementation",
    )
  }

  @Test
  fun `PB05 delayed pause rewind does not seek a newly selected book`() = runTest {
    val gate = CompletableDeferred<Int>()
    val readStarted = CompletableDeferred<Unit>()
    val rewindStore = object : DataStore<Int> {
      override val data: Flow<Int> = flow {
        readStarted.complete(Unit)
        emit(gate.await())
      }
      override suspend fun updateData(transform: suspend (Int) -> Int): Int = transform(gate.await())
    }
    val fixture = fixture(rewindStore)
    fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
    runCurrent()
    fixture.position = 60_000
    fixture.subject.pause()
    runCurrent()
    assertTrue(readStarted.isCompleted, "the old pause must be suspended on the configuration read")
    val other = fixture.book.copy(content = fixture.book.content.copy(id = BookId("file:///pb05/new"), positionInChapter = 120_000))
    coEvery { fixture.repo.get(other.id) } returns other
    fixture.subject.clearMediaItems()
    fixture.subject.setMediaItem(fixture.provider.mediaItem(other))
    runCurrent()
    assertEquals(120_000L, fixture.position, "new book installed before the old read completes")
    gate.complete(2)
    runCurrent()

    assertEquals(120_000L, fixture.position, "the delayed rewind belongs to the old book, not the newly installed book")
  }

  @Test
  fun `PB07 choosing chapter 37 while paused does not spend a resolve on saved chapter 1`() = runTest {
    val fixture = fixture(online = true, chapterCount = 37)
    fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.book))
    fixture.subject.prepare()
    runCurrent()
    fixture.subject.seekTo(36, 0)
    runCurrent()
    assertEquals(
      fixture.provider.playbackItems(fixture.book)[36].mediaId,
      fixture.queue.getOrNull(fixture.index)?.mediaId,
      "the paused user selection must reach chapter 37",
    )

    coVerify(exactly = 0) { val _ = fixture.catalog.resolveStreamUrl(match { it.chapterId == "c1" }, any()) }
  }

  private fun TestScope.fixture(
    rewind: DataStore<Int> = MemoryDataStore(0),
    online: Boolean = false,
    chapterCount: Int = 3,
  ): Fixture {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return Fixture(backgroundScope, DispatcherProvider(dispatcher, dispatcher, dispatcher), rewind, online, chapterCount)
  }

  private class Fixture(
    scope: CoroutineScope,
    dispatchers: DispatcherProvider,
    rewind: DataStore<Int>,
    online: Boolean,
    chapterCount: Int,
  ) {
    val book: Book = book(
      id = BookId(if (online) OnlineUri.buildBookUri("PBRegression", "saved") else "file:///pb-regression/book"),
      chapters = (1..chapterCount).map { number ->
        Chapter(
          id = ChapterId(if (online) OnlineUri.build("PBRegression", "saved", "c$number") else "file:///pb-regression/$number.wav"),
          name = "$number",
          duration = 180_000,
          fileLastModified = Instant.EPOCH,
          fileSize = 0,
          markData = emptyList(),
        )
      },
    )
    val queue = mutableListOf<MediaItem>()
    var index = 0
    var position = 0L
    val delegate = mockk<Player>(relaxed = true) {
      every { currentPosition } answers { position }
      every { currentMediaItemIndex } answers { index }
      every { currentMediaItem } answers { queue.getOrNull(index) }
      every { mediaItemCount } answers { queue.size }
      every { playWhenReady } returns false
      every { setMediaItems(any<List<MediaItem>>(), any(), any()) } answers {
        val replacement = firstArg<List<MediaItem>>()
        queue.clear()
        queue.addAll(replacement)
        index = secondArg()
        position = thirdArg()
      }
      every { addMediaItems(any<Int>(), any<List<MediaItem>>()) } answers {
        val _ = queue.addAll(firstArg(), secondArg())
      }
      every { clearMediaItems() } answers { queue.clear() }
      every { seekTo(any<Int>(), any<Long>()) } answers {
        index = firstArg()
        position = secondArg()
      }
    }
    val repo = mockk<BookRepository>(relaxed = true) {
      coEvery { get(book.id) } returns book
    }
    val catalog = mockk<OnlinePlaybackCatalog>(relaxed = true) {
      every { sessionResets } returns MutableSharedFlow<String>()
      every { isOnlineBookId(any()) } returns online
      coEvery { resolveStreamUrl(any(), any()) } returns ResolvedStream("https://example.com/audio.mp3")
    }
    val provider = MediaItemProvider(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    val subject = VoicePlayer(
      player = delegate,
      repo = repo,
      currentBookStoreId = MemoryDataStore<BookId?>(book.id),
      playbackModes = MemoryDataStore(emptyMap<String, Int>()),
      seekTimeStore = MemoryDataStore(2),
      btSkipToChapterStore = MemoryDataStore(true),
      autoRewindAmountStore = rewind,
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
