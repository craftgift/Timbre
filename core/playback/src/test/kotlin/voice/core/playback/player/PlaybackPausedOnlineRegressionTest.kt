package voice.core.playback.player

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookRepository
import voice.core.online.OnlinePreloadSettings
import voice.core.online.OnlineUri
import voice.core.online.ResolvedStream
import voice.core.playback.MemoryDataStore
import voice.core.playback.session.MediaItemProvider
import voice.core.playback.session.realChapterId
import voice.core.playback.session.search.book
import voice.core.playback.session.toMediaIdOrNull
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Real ExoPlayer reuse, with fake media periods instead of HTTP/audio output. */
@RunWith(AndroidJUnit4::class)
class PlaybackPausedOnlineRegressionTest {
  @Test
  fun `PB07 prepared ExoPlayer loads a paused replacement without another prepare as a control`() = runTest {
    val fixture = fixture()
    try {
      fixture.engine.setMediaItems(fixture.provider.playbackItems(fixture.local))
      fixture.engine.prepare()
      fixture.awaitReady()
      fixture.engine.pause()
      fixture.engine.clearMediaItems()
      fixture.engine.setMediaItems(fixture.provider.playbackItems(fixture.online))
      fixture.awaitReady()

      assertFalse(fixture.engine.playWhenReady)
      assertTrue(fixture.online.chapters.first().id in fixture.loadedChapters, "the control must exercise inherited ExoPlayer preparation")
    } finally {
      fixture.engine.release()
    }
  }

  @Test
  fun `PB07 paused online chapter choice cannot inherit preparation from the previous book`() = runTest {
    val fixture = fixture()
    try {
      fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.local))
      fixture.subject.prepare()
      runCurrent()
      fixture.awaitReady()
      fixture.subject.pause()
      fixture.subject.clearMediaItems()
      fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.online))
      fixture.subject.prepare()
      runCurrent()
      fixture.awaitSettled()

      fixture.subject.seekTo(36, 0L)
      runCurrent()
      assertEquals(fixture.online.chapters[36].id, fixture.engine.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
      assertFalse(fixture.engine.playWhenReady)
      assertFalse(
        fixture.online.chapters.first().id in fixture.loadedChapters,
        "PB07 saved c1 must never enter the real loading pipeline while selecting c37: ${fixture.loadedChapters}",
      )

      fixture.subject.play()
      runCurrent()
      fixture.awaitReady()
      assertTrue(
        fixture.online.chapters[36].id in fixture.loadedChapters,
        "the chosen chapter must still prepare when playback is requested",
      )
      assertFalse(fixture.online.chapters.first().id in fixture.loadedChapters)
    } finally {
      fixture.engine.release()
    }
  }

  @Test
  fun `PB07 a playback request still prepares the selected online book after reuse`() = runTest {
    val fixture = fixture()
    try {
      fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.local))
      fixture.subject.prepare()
      runCurrent()
      fixture.awaitReady()
      fixture.subject.pause()
      fixture.subject.clearMediaItems()
      fixture.subject.setMediaItem(fixture.provider.mediaItem(fixture.online))
      fixture.subject.prepare()
      fixture.subject.play()
      runCurrent()
      fixture.awaitReady()

      assertTrue(fixture.engine.playWhenReady)
      assertEquals(fixture.online.chapters.first().id, fixture.engine.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
      assertTrue(fixture.online.chapters.first().id in fixture.loadedChapters)
    } finally {
      fixture.engine.release()
    }
  }

  private fun TestScope.fixture(): Fixture {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return Fixture(backgroundScope, DispatcherProvider(dispatcher, dispatcher, dispatcher))
  }

  private class Fixture(
    scope: CoroutineScope,
    dispatchers: DispatcherProvider,
  ) {
    val local = book(
      id = BookId("file:///pb07-prepared/local"),
      chapters = listOf(chapter("file:///pb07-prepared/local/one.wav")),
    )
    val online = book(
      id = BookId(OnlineUri.buildBookUri("PBPrepared", "saved")),
      chapters = (1..37).map { chapter(OnlineUri.build("PBPrepared", "saved", "c$it")) },
    )
    val loadedChapters = CopyOnWriteArrayList<ChapterId>()
    val engine = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
      .setMediaSourceFactory(
        mockk {
          every { createMediaSource(any()) } answers {
            val item = firstArg<MediaItem>()
            val chapterId = checkNotNull(item.mediaId.toMediaIdOrNull()?.realChapterId)
            val timeline = FakeTimeline(
              FakeTimeline.TimelineWindowDefinition.Builder()
                .setPeriodCount(1)
                .setSeekable(true)
                .setDurationUs(TimeUnit.SECONDS.toMicros(180))
                .setMediaItem(item)
                .build(),
            )
            object : FakeMediaSource(timeline) {
              override fun createPeriod(
                id: MediaSource.MediaPeriodId,
                allocator: Allocator,
                startPositionUs: Long,
              ): MediaPeriod {
                val _ = loadedChapters.add(chapterId)
                return super.createPeriod(id, allocator, startPositionUs)
              }
            }
          }
        },
      )
      .build()
    val provider = MediaItemProvider(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    private val repository = mockk<BookRepository>(relaxed = true) {
      coEvery { get(local.id) } returns local
      coEvery { get(online.id) } returns online
    }
    val subject = VoicePlayer(
      player = engine,
      repo = repository,
      currentBookStoreId = MemoryDataStore<BookId?>(online.id),
      playbackModes = MemoryDataStore(emptyMap<String, Int>()),
      seekTimeStore = MemoryDataStore(2),
      btSkipToChapterStore = MemoryDataStore(true),
      autoRewindAmountStore = MemoryDataStore(0),
      mediaItemProvider = provider,
      onlinePlaybackCatalog = mockk(relaxed = true) {
        every { sessionResets } returns MutableSharedFlow<String>()
        every { isOnlineBookId(any()) } answers { firstArg<BookId>() == online.id }
        coEvery { resolveStreamUrl(any(), any()) } returns ResolvedStream("https://example.com/audio.mp3")
      },
      onlineChapterPrefetcher = mockk(relaxed = true),
      onlinePreloadSettingsStore = MemoryDataStore(OnlinePreloadSettings.Default.copy(enabled = false)),
      scope = scope,
      volumeGain = mockk(relaxed = true),
      sleepTimer = mockk(relaxed = true),
      analytics = mockk(relaxed = true),
      dispatcherProvider = dispatchers,
    )

    fun awaitReady() = awaitState { engine.playbackState == Player.STATE_READY }

    fun awaitSettled() = awaitState { engine.playbackState == Player.STATE_IDLE || engine.playbackState == Player.STATE_READY }

    private fun awaitState(condition: () -> Boolean) {
      val start = TimeSource.Monotonic.markNow()
      do {
        shadowOf(Looper.getMainLooper()).idle()
        if (condition()) return
        check(start.elapsedNow() < 5.seconds) {
          "PB07 ExoPlayer fixture did not settle: state=${engine.playbackState}, loaded=$loadedChapters"
        }
        Thread.sleep(5)
      } while (true)
    }
  }
}

private fun chapter(uri: String): Chapter = Chapter(
  id = ChapterId(uri),
  name = uri.substringAfterLast('/'),
  duration = 180_000L,
  fileLastModified = Instant.EPOCH,
  fileSize = 0L,
  markData = emptyList(),
)
