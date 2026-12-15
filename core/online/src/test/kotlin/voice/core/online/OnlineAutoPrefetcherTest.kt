package voice.core.online

import androidx.datastore.core.DataStore
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.common.PlaybackIoGate
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnlineAutoPrefetcherTest {

  private lateinit var server: MockWebServer
  private val catalog = mockk<OnlinePlaybackCatalog>()
  private lateinit var fileCache: OnlineChapterFileCache
  private lateinit var chapterStore: OnlineChapterStore
  private lateinit var settings: FakeStore<OnlinePreloadSettings>
  private var metered = false
  private val guard = OnlineChapterWriteGuard()

  private val startRef = OnlineChapterRef("A", "b1", "c1")

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
    val cacheBase = createTempDirectory("auto-prefetch").toFile()
    fileCache = OnlineChapterFileCache(File(cacheBase, OnlineChapterFileCache.CACHE_DIR))
    chapterStore = OnlineChapterStore(createTempDirectory("auto-chapters").toFile())
    settings = FakeStore(OnlinePreloadSettings.Default)
    metered = false
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun `stores the next chapter and marks it as prefetched`() = runTest {
    stubBook()
    enqueueAudio()
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(1, run.stored)
    assertNull(run.failure)
    assertNull(run.skip)
    val next = OnlineChapterRef("A", "b1", "c2")
    assertTrue(fileCache.isCached(next))
    assertEquals(1, fileCache.autoIndex.count("A", "b1"))
    assertEquals(1, prefetcher().cachedChaptersAhead(startRef, 1))
    assertEquals(1, server.requestCount)
  }

  @Test
  fun `stores the configured number of chapters one after another`() = runTest {
    stubBook()
    enqueueAudio()
    enqueueAudio()
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())

    val run = prefetcher().prefetchNext(startRef, count = 2)

    assertEquals(2, run.stored)
    assertTrue(fileCache.isCached(OnlineChapterRef("A", "b1", "c2")))
    assertTrue(fileCache.isCached(OnlineChapterRef("A", "b1", "c3")))
    assertEquals(2, prefetcher().cachedChaptersAhead(startRef, 2))
  }

  @Test
  fun `does nothing on mobile data when wifi only is on`() = runTest {
    stubBook()
    metered = true
    settings = FakeStore(OnlinePreloadSettings.Default.copy(wifiOnly = true))

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(OnlinePrefetchSkip.METERED, run.skip)
    assertEquals(0, run.stored)
    assertEquals(0, server.requestCount)
    assertEquals(0, fileCache.autoIndex.count("A", "b1"))
  }

  @Test
  fun `downloads on mobile data when the user allowed it`() = runTest {
    stubBook()
    enqueueAudio()
    metered = true
    settings = FakeStore(OnlinePreloadSettings.Default.copy(wifiOnly = false))
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(1, run.stored)
    assertEquals(1, server.requestCount)
  }

  @Test
  fun `does nothing when the switch is off`() = runTest {
    stubBook()
    settings = FakeStore(OnlinePreloadSettings.Default.copy(enabled = false))

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(OnlinePrefetchSkip.DISABLED, run.skip)
    assertEquals(0, server.requestCount)
  }

  @Test
  fun `reports a rate limited resolve with its status`() = runTest {
    stubBook()
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Failure(
      kind = OnlinePlaybackErrorKind.NETWORK,
      detail = "HTTP 429",
      httpStatusCode = 429,
      retryAfterMs = 30_000L,
    )

    val run = prefetcher().prefetchNext(startRef, count = 1)

    val failure = assertNotNull(run.failure)
    assertEquals(OnlinePrefetchFailureReason.RESOLVE, failure.reason)
    assertEquals(429, failure.resolution?.httpStatusCode)
    assertEquals(0, server.requestCount)
    assertFalse(fileCache.isCached(OnlineChapterRef("A", "b1", "c2")))
  }

  @Test
  fun `a broken transfer is reported and nothing is published`() = runTest {
    stubBook()
    server.enqueue(
      MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/html")
        .body("<!doctype html><html><body>link expired</body></html>")
        .build(),
    )
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(OnlinePrefetchFailureReason.NOT_AUDIO, run.failure?.reason)
    assertEquals(0, fileCache.autoIndex.count("A", "b1"))
    assertFalse(fileCache.isCached(OnlineChapterRef("A", "b1", "c2")))
  }

  @Test
  fun `chapters that are already on the device are not downloaded again`() = runTest {
    stubBook()
    fileCache.fileFor(OnlineChapterRef("A", "b1", "c2")).apply {
      parentFile?.mkdirs()
      writeText("already here")
    }
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(0, run.stored)
    assertEquals(OnlinePrefetchSkip.ALREADY_CACHED, run.skip)
    assertEquals(0, server.requestCount)
  }

  @Test
  fun `skips a chapter a cache job is already writing`() = runTest {
    stubBook()
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())
    val busy = OnlineChapterRef("A", "b1", "c2")
    assertTrue(guard.tryAcquire(busy))

    val run = prefetcher().prefetchNext(startRef, count = 1)

    assertEquals(OnlinePrefetchSkip.BUSY, run.skip)
    assertEquals(0, run.stored)
    assertEquals(0, server.requestCount)
    guard.release(busy)
  }

  @Test
  fun `the budget drops the oldest half of the prefetched chapters`() = runTest {
    val first = OnlineChapterRef("A", "b1", "old")
    val second = OnlineChapterRef("A", "b1", "mid")
    val keep = OnlineChapterRef("A", "b1", "new")
    for ((index, ref) in listOf(first, second, keep).withIndex()) {
      fileCache.fileFor(ref).apply { parentFile?.mkdirs() }.writeBytes(ByteArray(1024))
      fileCache.recordAuto(ref, 1024, index.toLong())
    }

    assertTrue(prefetcher().enforceBudget(2 * 1024, keep = keep))

    assertFalse(fileCache.isCached(first))
    assertNull(fileCache.autoIndex.entryFor(first))
    assertFalse(fileCache.isCached(second))
    assertNull(fileCache.autoIndex.entryFor(second))
    assertTrue(fileCache.isCached(keep))
  }

  @Test
  fun `a chapter larger than the whole budget is dropped again`() = runTest {
    val keep = OnlineChapterRef("A", "b1", "huge")
    fileCache.fileFor(keep).apply { parentFile?.mkdirs() }.writeBytes(ByteArray(4096))
    fileCache.recordAuto(keep, 4096, 0)

    assertFalse(prefetcher().enforceBudget(1024, keep = keep))

    assertFalse(fileCache.isCached(keep))
    assertNull(fileCache.autoIndex.entryFor(keep))
  }

  @Test
  fun `clearing the prefetched chapters keeps the manual ones`() = runTest {
    stubBook()
    enqueueAudio()
    coEvery { catalog.resolveStreamDetail(any()) } returns StreamResolution.Success(audio())
    val prefetched = prefetcher().prefetchNext(startRef, count = 1)
    assertEquals(1, prefetched.stored)
    val manual = OnlineChapterRef("A", "b1", "c1")
    fileCache.fileFor(manual).apply {
      parentFile?.mkdirs()
      writeText("manual cache")
    }

    val dropped = prefetcher().clearPrefetched("A", "b1")

    assertEquals(1, dropped)
    assertEquals(0, fileCache.autoIndex.count("A", "b1"))
    assertFalse(fileCache.isCached(OnlineChapterRef("A", "b1", "c2")))
    assertTrue(fileCache.isCached(manual))
  }

  private fun audio(): ResolvedStream = ResolvedStream(server.url("/audio.mp3").toString())

  private fun enqueueAudio() {
    server.enqueue(MockResponse.Builder().code(200).body("fake-audio-bytes".repeat(64)).build())
  }

  private fun stubBook() {
    coEvery { catalog.lookupOnlineBook("A", "b1") } returns OnlineBook(
      source = "A",
      bookId = "b1",
      title = "T",
      currentChapterId = "c1",
      chapters = (1..3).map { index ->
        OnlineChapter(id = "c$index", title = "第${index}集", order = index)
      },
    )
  }

  private fun prefetcher(): OnlineAutoPrefetcher = OnlineAutoPrefetcher(
    catalog = catalog,
    chapterStore = chapterStore,
    fileCache = fileCache,
    httpClient = OkHttpClient(),
    baseUrlStore = FakeStore(""),
    tokenStore = FakeStore(""),
    meteredNetworkChecker = MeteredNetworkChecker { metered },
    playbackIoGate = PlaybackIoGate(),
    writeGuard = guard,
    settingsStore = settings,
  )

  private class FakeStore<T>(initial: T) : DataStore<T> {
    private val state = MutableStateFlow(initial)

    override val data: Flow<T> = state

    override suspend fun updateData(transform: suspend (T) -> T): T {
      val next = transform(state.value)
      state.value = next
      return next
    }
  }
}
