package voice.core.playback.session

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.BookRepository
import voice.core.online.OnlineBook
import voice.core.online.OnlineChapter
import voice.core.online.OnlineHlsStreams
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineSourceService
import voice.core.online.OnlineUri
import voice.core.online.ResolvedStream
import voice.core.playback.MemoryDataStore
import voice.core.playback.session.search.book
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertSame

@RunWith(AndroidJUnit4::class)
class PlaybackSessionRegressionTest {

  @After
  fun clearHlsRegistry() {
    OnlineHlsStreams.clear()
  }

  @Test
  fun `PB02 a rebuilt online HLS item keeps its dedicated data source`() {
    val ref = OnlineUri.build("regression", "pb02", "one")
    val original = MediaItem.Builder()
      .setMediaId(
        kotlinx.serialization.json.Json.encodeToString(
          MediaId.serializer(),
          MediaId.Chapter(BookId("online://book/regression/pb02"), ChapterId(ref)),
        ),
      )
      .setUri(ref)
      .build()
    val stream = ResolvedStream("https://cdn.example/pb02/index.m3u8", mapOf("Referer" to "https://source.example/"))
    val dedicated = mockk<HlsMediaSource.Factory>()
    val default = mockk<MediaSource.Factory>()
    val dedicatedSource = mockk<HlsMediaSource>()
    val defaultSource = mockk<MediaSource>()
    val catalog = mockk<OnlinePlaybackCatalog> {
      every { peekStreamUrl(any()) } returns stream
    }
    every { dedicated.createMediaSource(any()) } returns dedicatedSource
    every { default.createMediaSource(any()) } returns defaultSource
    val factory = OnlineHlsMediaSourceFactory(default, dedicated, catalog)
    assertSame(dedicatedSource, factory.createMediaSource(original), "initial online URI is the healthy control")

    val rebuilt = OnlineHlsMediaSourceFactory.hlsMediaItem(original, stream.url)
    assertSame(
      dedicatedSource,
      factory.createMediaSource(rebuilt),
      "late rebuild/expired refresh must preserve the online HLS data source and its source headers",
    )
    verify(exactly = 0) { default.createMediaSource(any()) }
  }

  @Test
  fun `PB03 equal size chapter replacement updates the queue`() = runTest {
    assertPlaylistUpdate(listOf("A", "D", "C"), expectRebuild = true)
  }

  @Test
  fun `PB03 equal size chapter reorder updates the queue`() = runTest {
    assertPlaylistUpdate(listOf("A", "C", "B"), expectRebuild = true)
  }

  @Test
  fun `PB03 appending chapters is a healthy synchronization control`() = runTest {
    assertPlaylistUpdate(listOf("A", "B", "C", "D"), expectRebuild = false)
  }

  @Test
  fun `PB03 unchanged chapters do not rebuild the queue`() = runTest {
    assertPlaylistUpdate(listOf("A", "B", "C"), expectRebuild = false)
  }

  private suspend fun kotlinx.coroutines.test.TestScope.assertPlaylistUpdate(
    next: List<String>,
    expectRebuild: Boolean,
  ) {
    val id = BookId("file:///regression/pb03")
    val old = book(listOf("A", "B", "C").map(::chapter), id, positionInChapter = 5_000)
    var fresh = old
    val contents = MutableStateFlow(listOf(old.content))
    val provider = MediaItemProvider(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    val queue = provider.playbackItems(old).toMutableList()
    val player = mockk<Player>(relaxed = true) {
      every { mediaItemCount } answers { queue.size }
      every { currentMediaItem } answers { queue.firstOrNull() }
      every { currentPosition } returns 5_000L
      every { playWhenReady } returns true
      every { playbackState } returns Player.STATE_READY
      every { getMediaItemAt(any()) } answers { queue[firstArg()] }
      every { addMediaItems(any<Int>(), any<List<MediaItem>>()) } answers {
        val _ = queue.addAll(firstArg(), secondArg())
      }
      every { setMediaItems(any<List<MediaItem>>(), any(), any()) } answers {
        val items = firstArg<List<MediaItem>>()
        queue.clear()
        queue.addAll(items)
      }
    }
    val repo = mockk<BookRepository> {
      coEvery { get(id) } answers { fresh }
    }
    val contentRepo = mockk<BookContentRepo> {
      every { flow() } returns contents
    }
    val online = mockk<OnlinePlaybackCatalog> {
      every { shelfBooks() } returns flowOf(emptyList())
      every { chapterWindowsVersion } returns MutableStateFlow(0)
      every { isOnlineBookId(id) } returns false
    }
    BookPlaylistSynchronizer(repo, contentRepo, online, provider, backgroundScope).attachTo(player)
    runCurrent()
    coVerify(exactly = 1) { val _ = repo.get(id) }
    assertEquals(provider.playbackItems(old).map { it.mediaId }, queue.map { it.mediaId })
    fresh = book(next.map(::chapter), id, positionInChapter = 5_000)
    contents.value = listOf(fresh.content)
    runCurrent()
    coVerify(exactly = if (next == listOf("A", "B", "C")) 1 else 2) { val _ = repo.get(id) }

    assertEquals(
      provider.playbackItems(fresh).map {
        it.mediaId
      },
      queue.map { it.mediaId },
      "directory refresh must update identities even when count is unchanged",
    )
    verify(exactly = if (expectRebuild) 1 else 0) { player.setMediaItems(any<List<MediaItem>>(), 0, 5_000L) }
  }

  @Test
  fun `PB09 unknown online duration is not a thirty minute hard clip`() = runTest {
    val onlineBook = OnlineBook(
      source = "regression",
      bookId = "pb09",
      title = "Unknown duration",
      author = "",
      cover = "",
      chapters = listOf(OnlineChapter("one", "One", 0, 1)),
    )
    val service = mockk<OnlineSourceService> {
      coEvery { shelfBook(onlineBook.key) } returns onlineBook
    }
    val catalog = OnlinePlaybackCatalog(service, MemoryDataStore(listOf(onlineBook)), mockk())
    val id = BookId(OnlineUri.buildBookUri(onlineBook.source, onlineBook.bookId))
    val assembled = checkNotNull(catalog.book(id))
    val provider = MediaItemProvider(mockk(), mockk(), mockk(), mockk(), mockk(), mockk())
    val item = provider.playbackItems(assembled).single()

    assertEquals(
      C.TIME_END_OF_SOURCE,
      item.clippingConfiguration.endPositionMs,
      "unknown source duration must remain open ended; a UI placeholder must not truncate longer media",
    )
  }

  private fun chapter(name: String): Chapter = Chapter(
    id = ChapterId("file:///regression/pb03/$name.wav"),
    name = name,
    duration = 60_000,
    fileLastModified = Instant.EPOCH,
    fileSize = 0,
    markData = emptyList(),
  )
}
