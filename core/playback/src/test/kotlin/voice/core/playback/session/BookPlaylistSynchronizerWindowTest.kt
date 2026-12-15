package voice.core.playback.session

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.runner.RunWith
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookContentRepo
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineUri
import voice.core.playback.session.search.book
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(AndroidJUnit4::class)
class BookPlaylistSynchronizerWindowTest {

  @Test
  fun `unshelved window eviction preserves current identity and position after duration healing`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    val oldCurrent = fixture.player.currentMediaItem!!

    // The source drops the old prefix, and a measured duration changes the
    // current mark's media id while its stable chapter identity stays intact.
    fixture.publish(listOf(fixture.chapters[1].copy(duration = 90_000), fixture.chapters[2], fixture.chapters[3]))
    runCurrent()

    assertEquals(0, fixture.index)
    assertEquals(12_345L, fixture.position)
    assertEquals(oldCurrent.playlistIdentity(), fixture.player.currentMediaItem?.playlistIdentity())
    assertSame(oldCurrent, fixture.player.currentMediaItem)
    assertEquals(fixture.chapters[3].id, fixture.items.last().mediaId.toMediaIdOrNull()?.realChapterId)
    verifyOrder {
      fixture.player.addMediaItems(any<List<MediaItem>>())
      fixture.player.removeMediaItems(0, 1)
    }
    verify(exactly = 0) { fixture.player.setMediaItems(any<List<MediaItem>>(), any(), any()) }
    verify(exactly = 0) { fixture.player.play() }
  }

  @Test
  fun `ended playing sliding window resumes at the following item from zero`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.index = fixture.items.lastIndex
    fixture.position = 60_000
    fixture.state = Player.STATE_ENDED
    fixture.requested = true

    fixture.publish(listOf(fixture.chapters[1], fixture.chapters[2], fixture.chapters[3]))
    runCurrent()

    assertEquals(fixture.chapters[3].id, fixture.player.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
    assertEquals(0L, fixture.position)
    verify(exactly = 1) { fixture.player.seekTo(2, 0L) }
    verify(exactly = 0) { fixture.player.setMediaItems(any<List<MediaItem>>(), any(), any()) }
    verify(exactly = 1) { fixture.player.play() }
  }

  @Test
  fun `ended prefix append resumes the first appended item from zero`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.index = fixture.items.lastIndex
    fixture.position = 60_000
    fixture.state = Player.STATE_ENDED
    fixture.requested = true

    fixture.publish(fixture.chapters)
    runCurrent()

    assertEquals(fixture.chapters[3].id, fixture.player.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
    assertEquals(0L, fixture.position)
    verify(exactly = 1) { fixture.player.seekTo(3, 0L) }
    verify(exactly = 1) { fixture.player.play() }
    verify(exactly = 0) { fixture.player.setMediaItems(any<List<MediaItem>>(), any(), any()) }
  }

  @Test
  fun `ended paused window rebuild preserves current item without resuming`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.index = fixture.items.lastIndex
    fixture.position = 60_000
    fixture.state = Player.STATE_ENDED
    fixture.requested = false

    fixture.publish(listOf(fixture.chapters[1], fixture.chapters[2], fixture.chapters[3]))
    runCurrent()

    assertEquals(fixture.chapters[2].id, fixture.player.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
    assertEquals(60_000L, fixture.position)
    verify(exactly = 0) { fixture.player.play() }
  }

  @Test
  fun `arbitrary nonprefix edit still rebuilds at the current identity and position`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()

    fixture.publish(listOf(fixture.chapters[1], fixture.chapters[3], fixture.chapters[2]))
    runCurrent()

    assertEquals(fixture.chapters[1].id, fixture.player.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
    assertEquals(12_345L, fixture.position)
    verify(exactly = 1) { fixture.player.setMediaItems(any<List<MediaItem>>(), 0, 12_345L) }
    verify(exactly = 0) { fixture.player.removeMediaItems(any(), any()) }
    verify(exactly = 0) { fixture.player.play() }
  }

  @Test
  fun `arbitrary nonprefix edit at ended still resumes following item from zero`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.index = fixture.items.lastIndex
    fixture.position = 60_000
    fixture.state = Player.STATE_ENDED
    fixture.requested = true

    fixture.publish(listOf(fixture.chapters[1], fixture.chapters[3], fixture.chapters[2], fixture.chapters[0]))
    runCurrent()

    assertEquals(fixture.chapters[0].id, fixture.player.currentMediaItem?.mediaId?.toMediaIdOrNull()?.realChapterId)
    assertEquals(0L, fixture.position)
    verify(exactly = 1) { fixture.player.setMediaItems(any<List<MediaItem>>(), 3, 0L) }
    verify(exactly = 1) { fixture.player.play() }
  }

  @Test
  fun `paused transition and ended events do not request a chapter window`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()

    fixture.listener.captured.onMediaItemTransition(fixture.player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
    fixture.listener.captured.onIsPlayingChanged(false)
    fixture.listener.captured.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    fixture.listener.captured.onPlaybackStateChanged(Player.STATE_ENDED)
    runCurrent()

    coVerify(exactly = 0) { fixture.catalog.ensureChapterWindow(any(), any(), any()) }
  }

  @Test
  fun `playing transition and ended events request a window for the current chapter`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.requested = true

    fixture.listener.captured.onMediaItemTransition(fixture.player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
    runCurrent()
    fixture.listener.captured.onIsPlayingChanged(true)
    runCurrent()
    fixture.listener.captured.onPlaybackStateChanged(Player.STATE_ENDED)
    runCurrent()

    coVerify(exactly = 2) { fixture.catalog.ensureChapterWindow(fixture.id, fixture.chapters[1].id, false) }
    coVerify(exactly = 1) { fixture.catalog.ensureChapterWindow(fixture.id, fixture.chapters[1].id, true) }
  }

  @Test
  fun `ended demand retries after a source failure without duplicate in flight calls`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.requested = true
    fixture.state = Player.STATE_ENDED
    val resolved = CompletableDeferred<Unit>()
    coEvery { fixture.catalog.ensureChapterWindow(fixture.id, fixture.chapters[1].id, true) } coAnswers {
      resolved.await()
      error("temporary source failure")
    }

    fixture.listener.captured.onPlaybackStateChanged(Player.STATE_ENDED)
    runCurrent()
    fixture.listener.captured.onPlaybackStateChanged(Player.STATE_ENDED)
    runCurrent()
    coVerify(exactly = 1) { fixture.catalog.ensureChapterWindow(any(), any(), true) }
    resolved.complete(Unit)
    runCurrent()

    advanceTimeBy(5_000)
    runCurrent()
    coVerify(exactly = 2) { fixture.catalog.ensureChapterWindow(any(), any(), true) }
    verify(exactly = 0) { fixture.player.seekTo(any<Int>(), any()) }
  }

  @Test
  fun `buffering playback request retries the window and pausing cancels retries`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    fixture.requested = true
    fixture.state = Player.STATE_BUFFERING

    fixture.listener.captured.onPlayWhenReadyChanged(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    runCurrent()
    coVerify(exactly = 1) { fixture.catalog.ensureChapterWindow(fixture.id, fixture.chapters[1].id, false) }
    advanceTimeBy(5_000)
    runCurrent()
    coVerify(exactly = 2) { fixture.catalog.ensureChapterWindow(fixture.id, fixture.chapters[1].id, false) }

    fixture.requested = false
    fixture.listener.captured.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
    advanceTimeBy(15_000)
    runCurrent()
    coVerify(exactly = 2) { fixture.catalog.ensureChapterWindow(any(), any(), any()) }
  }

  @Test
  fun `switching books requests the new tail before the old request returns`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    val blocked = CompletableDeferred<Unit>()
    coEvery { fixture.catalog.ensureChapterWindow(fixture.id, any(), any()) } coAnswers { blocked.await() }
    fixture.requested = true
    fixture.listener.captured.onIsPlayingChanged(true)
    runCurrent()
    val other = BookId(OnlineUri.buildBookUri("window-test", "other"))
    every { fixture.catalog.isOnlineBookId(other) } returns true
    fixture.switchTo(other)
    fixture.state = Player.STATE_ENDED
    fixture.listener.captured.onMediaItemTransition(fixture.player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
    runCurrent()
    coVerify(exactly = 1) { fixture.catalog.ensureChapterWindow(other, any(), true) }
    blocked.complete(Unit)
  }

  @Test
  fun `overlapping player events do not duplicate an in flight window request`() = runTest {
    val fixture = Fixture(backgroundScope)
    fixture.attach()
    runCurrent()
    val resolved = CompletableDeferred<Unit>()
    coEvery { fixture.catalog.ensureChapterWindow(any(), any(), any()) } coAnswers { resolved.await() }
    fixture.requested = true

    fixture.listener.captured.onIsPlayingChanged(true)
    runCurrent()
    fixture.listener.captured.onMediaItemTransition(fixture.player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
    fixture.listener.captured.onPlaybackStateChanged(Player.STATE_ENDED)
    runCurrent()
    coVerify(exactly = 1) { fixture.catalog.ensureChapterWindow(any(), any(), any()) }

    resolved.complete(Unit)
    runCurrent()
    fixture.listener.captured.onMediaItemTransition(fixture.player.currentMediaItem, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
    runCurrent()
    coVerify(exactly = 2) { fixture.catalog.ensureChapterWindow(any(), any(), any()) }
  }

  private class Fixture(scope: CoroutineScope) {
    val id = BookId(OnlineUri.buildBookUri("window-test", "book"))
    val chapters = (0..3).map { index ->
      Chapter(
        id = ChapterId(OnlineUri.build("window-test", "book", "$index")),
        name = "Chapter $index",
        duration = 60_000,
        fileLastModified = Instant.EPOCH,
        markData = emptyList(),
        fileSize = 0,
      )
    }
    private var currentBook = book(chapters.take(3), id)
    private val version = MutableStateFlow(0)
    var items = mediaItems(currentBook)
    var index = 1
    var position = 12_345L
    var requested = false
    var state = Player.STATE_READY
    val listener = slot<Player.Listener>()
    val player = mockk<Player> {
      every { addListener(capture(listener)) } just Runs
      every { mediaItemCount } answers { items.size }
      every { currentMediaItem } answers { items.getOrNull(index) }
      every { currentMediaItemIndex } answers { index }
      every { currentPosition } answers { position }
      every { playWhenReady } answers { requested }
      every { playbackState } answers { state }
      every { getMediaItemAt(any()) } answers { items[firstArg()] }
      every { setMediaItems(any<List<MediaItem>>(), any(), any()) } answers {
        items = firstArg()
        index = secondArg()
        position = thirdArg()
      }
      every { seekTo(any<Int>(), any()) } answers {
        index = firstArg()
        position = secondArg()
      }
      every { play() } just Runs
      every { addMediaItems(any<List<MediaItem>>()) } answers {
        items = items + firstArg<List<MediaItem>>()
      }
      every { removeMediaItems(any(), any()) } answers {
        val from = firstArg<Int>()
        val until = secondArg<Int>()
        items = items.take(from) + items.drop(until)
        index -= until - from
      }
    }
    val catalog = mockk<OnlinePlaybackCatalog> {
      every { shelfBooks() } returns MutableStateFlow(emptyList())
      every { chapterWindowsVersion } returns version
      every { isOnlineBookId(id) } returns true
      coEvery { book(id) } answers { currentBook }
      coEvery { ensureChapterWindow(any(), any(), any()) } just Runs
    }
    private val provider = mockk<MediaItemProvider> {
      every { playbackItemIds(any(), any()) } answers {
        mediaItems(firstArg()).take(secondArg()).map { it.mediaId }
      }
      every { playbackItems(any()) } answers { mediaItems(firstArg()) }
      coEvery { appendPlaylistTail(any(), any()) } answers {
        items = items + mediaItems(secondArg()).drop(items.size)
      }
    }
    private val synchronizer = BookPlaylistSynchronizer(
      bookRepository = mockk(),
      contentRepo = mockk<BookContentRepo> {
        every { flow() } returns MutableStateFlow(emptyList())
      },
      onlinePlaybackCatalog = catalog,
      mediaItemProvider = provider,
      scope = scope,
    )

    fun attach() = synchronizer.attachTo(player)

    fun switchTo(other: BookId) {
      val chapter = chapters.first().copy(id = ChapterId(OnlineUri.build("window-test", "other", "0")))
      items = mediaItems(book(listOf(chapter), other))
      index = 0
    }

    fun publish(chapters: List<Chapter>) {
      currentBook = book(chapters, id)
      version.value++
    }

    private fun mediaItems(book: Book): List<MediaItem> = book.playbackItems().map {
      MediaItem.Builder()
        .setMediaId(Json.encodeToString(MediaId.serializer(), it.mediaId))
        .build()
    }
  }
}
