package voice.core.online

import androidx.datastore.core.DataStore
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import voice.core.common.DispatcherProvider
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class OnlineSourceServiceTest {

  private val testDispatcher = UnconfinedTestDispatcher()
  private val dispatcherProvider = DispatcherProvider(testDispatcher, testDispatcher, testDispatcher)
  private val chapterStore = OnlineChapterStore(createTempDirectory("online-chapters").toFile())
  private val coverStore = OnlineCoverStore(createTempDirectory("online-covers").toFile())
  private val booksStore = FakeBooksStore()
  private val service = OnlineSourceService(
    FakeStore(false),
    FakeStore(""),
    FakeStore(""),
    FakeStore(""),
    booksStore,
    chapterStore,
    coverStore,
    OkHttpClient(),
    mockk(),
    dispatcherProvider,
    emptySet(),
  )

  @Test
  fun `audio rate limit blocks repeated API calls until Retry-After`() = runTest {
    val server = MockWebServer()
    server.start()
    try {
      server.enqueue(
        MockResponse.Builder()
          .code(429)
          .addHeader("Retry-After", "30")
          .body("limited")
          .build(),
      )
      val rateLimitedService = OnlineSourceService(
        FakeStore(true),
        FakeStore(server.url("/").toString().trimEnd('/')),
        FakeStore("credential"),
        FakeStore("token"),
        FakeBooksStore(),
        chapterStore,
        coverStore,
        OkHttpClient(),
        OnlineSourceClient.create(OkHttpClient()),
        dispatcherProvider,
        emptySet(),
      )

      val first = assertFailsWith<OnlineSourceException> {
        rateLimitedService.resolveDirectUrl("A", "book", "chapter-1")
      }
      val second = assertFailsWith<OnlineSourceException> {
        rateLimitedService.resolveDirectUrl("A", "book", "chapter-2")
      }

      assertEquals(429, first.httpStatusCode)
      assertEquals(429, second.httpStatusCode)
      assertEquals(30_000L, second.retryAfterMs)
      assertEquals(1, server.requestCount)
    } finally {
      server.close()
    }
  }

  @Test
  fun `re-adding keeps position skip settings and measured durations`() = runTest {
    service.addToShelf(
      OnlineBook(
        source = "A",
        bookId = "b1",
        title = "T",
        currentChapterId = "c2",
        positionMs = 42_000L,
        skipIntroMs = 5_000L,
        skipOutroMs = 3_000L,
        chapters = listOf(
          OnlineChapter(id = "c1", title = "第1集", durationSeconds = 1800),
          OnlineChapter(id = "c2", title = "第2集", durationSeconds = 1750),
        ),
      ),
    )

    // the search dialog hands over a fresh copy without any local state
    service.addToShelf(
      OnlineBook(
        source = "A",
        bookId = "b1",
        title = "T",
        chapters = listOf(
          OnlineChapter(id = "c1", title = "第1集", durationSeconds = 0),
          OnlineChapter(id = "c2", title = "第2集", durationSeconds = 0),
          OnlineChapter(id = "c3", title = "第3集", durationSeconds = 1700),
        ),
      ),
    )

    val stored = booksStore.data.first().single()
    assertEquals("c2", stored.currentChapterId)
    assertEquals(42_000L, stored.positionMs)
    assertEquals(5_000L, stored.skipIntroMs)
    assertEquals(3_000L, stored.skipOutroMs)
    // the chapter list lives in its own file since the split
    assertEquals(emptyList(), stored.chapters)
    val chapters = chapterStore.chapters("A::b1")
    assertEquals(3, chapters.size)
    assertEquals(1800, chapters.single { it.id == "c1" }.durationSeconds)
    assertEquals(1700, chapters.single { it.id == "c3" }.durationSeconds)
  }

  @Test
  fun `addToShelf downloads the cover and rewrites it to a local file`() = runTest {
    val server = MockWebServer()
    server.start()
    val coverBytes = "fake-png-bytes".repeat(16)
    server.enqueue(MockResponse.Builder().code(200).body(coverBytes).build())

    val service = OnlineSourceService(
      FakeStore(false),
      FakeStore(""),
      FakeStore(""),
      FakeStore(""),
      booksStore,
      chapterStore,
      coverStore,
      OkHttpClient(),
      mockk(),
      dispatcherProvider,
      emptySet(),
    )
    service.addToShelf(
      OnlineBook(
        source = "A",
        bookId = "b1",
        title = "T",
        cover = server.url("/cover.jpg").toString(),
      ),
    )

    // the download runs on the background cover scope: wait wall-clock
    withContext(Dispatchers.IO) {
      val mark = TimeSource.Monotonic.markNow()
      while (booksStore.data.first().singleOrNull()?.cover?.startsWith("file:") != true) {
        check(mark.elapsedNow() < 5_000.milliseconds) { "the cover was never rewritten to a local file" }
        Thread.sleep(10)
      }
    }

    val stored = booksStore.data.first().single()
    val file = assertNotNull(coverStore.file("A::b1"))
    assertEquals(file.toURI().toString(), stored.cover)
    assertEquals(coverBytes, file.readText())
    server.close()
  }

  @Test
  fun `a non-image cover response keeps the remote url`() = runTest {
    val server = MockWebServer()
    server.start()
    server.enqueue(MockResponse.Builder().code(200).body("<html>gateway error</html>").build())

    val service = OnlineSourceService(
      FakeStore(false),
      FakeStore(""),
      FakeStore(""),
      FakeStore(""),
      booksStore,
      chapterStore,
      coverStore,
      OkHttpClient(),
      mockk(),
      dispatcherProvider,
      emptySet(),
    )
    service.addToShelf(
      OnlineBook(
        source = "A",
        bookId = "b2",
        title = "T",
        cover = server.url("/cover").toString(),
      ),
    )

    // give the background download time to run; an error page must neither be
    // stored nor rewrite the record
    withContext(Dispatchers.IO) {
      Thread.sleep(500)
    }

    assertNull(coverStore.file("A::b2"))
    assertTrue(booksStore.data.first().single().cover.startsWith("http"))
    server.close()
  }

  @Test
  fun `backfill rewrites a remote record from an existing local cover`() = runTest {
    val file = assertNotNull(coverStore.write("A::b3", byteArrayOf(1, 2, 3)))
    booksStore.updateData {
      listOf(OnlineBook(source = "A", bookId = "b3", title = "T", cover = "https://example.com/cover.jpg"))
    }

    service.backfillCovers()

    // served from the existing file without touching the network
    assertEquals(file.toURI().toString(), booksStore.data.first().single().cover)
  }

  @Test
  fun `backfill falls back to the url when the cover file is gone`() = runTest {
    booksStore.updateData {
      listOf(
        OnlineBook(
          source = "A",
          bookId = "b5",
          title = "T",
          cover = "file:/data/user/0/app/files/online_covers/dead.img",
          coverUrl = "http://127.0.0.1:9/cover.jpg",
        ),
      )
    }

    service.backfillCovers()

    // the download cannot succeed here; the record must still stop pointing
    // at a file that does not exist
    assertEquals("http://127.0.0.1:9/cover.jpg", booksStore.data.first().single().cover)
  }

  @Test
  fun `restoring a cover path of another device falls back to its url`() = runTest {
    service.restoreShelfEntry(
      OnlineBook(
        source = "A",
        bookId = "b7",
        title = "T",
        cover = "file:/data/user/0/another.device/files/online_covers/dead.img",
        coverUrl = "https://example.com/cover.jpg",
      ),
    )

    val stored = booksStore.data.first().single()
    assertEquals("https://example.com/cover.jpg", stored.cover)
    assertEquals("https://example.com/cover.jpg", stored.coverUrl)
  }

  @Test
  fun `restoring keeps a cover file that is really on this device`() = runTest {
    val file = assertNotNull(coverStore.write("A::b8", byteArrayOf(9, 9)))

    service.restoreShelfEntry(
      OnlineBook(source = "A", bookId = "b8", title = "T", cover = file.toURI().toString()),
    )

    assertEquals(file.toURI().toString(), booksStore.data.first().single().cover)
  }

  @Test
  fun `extension sources work without any server configuration`() = runTest {
    val backend = FakeExtensionBackend()
    val service = OnlineSourceService(
      FakeStore(false),
      FakeStore(""),
      FakeStore(""),
      FakeStore(""),
      FakeBooksStore(),
      chapterStore,
      coverStore,
      OkHttpClient(),
      mockk(relaxed = false),
      dispatcherProvider,
      setOf(backend),
    )

    // isConfigured() must be true from the extension alone, and the server
    // client must never be touched
    assertEquals(true, service.isConfigured())
    assertEquals(
      listOf(OnlineSourceInfo(name = "jdr:demo", displayName = "演示源", enabled = true)),
      service.sources(),
    )
    assertEquals(
      listOf(OnlineSearchResult(source = "jdr:demo", bookId = "b1", title = "书")),
      service.search("jdr:demo", "斗罗"),
    )
    assertEquals(
      listOf(OnlineChapter(id = "c1", title = "第1集", order = 1)),
      service.chapters("jdr:demo", "b1"),
    )
    assertEquals("https://audio.example.com/a.mp3", service.resolveDirectUrl("jdr:demo", "b1", "c1")?.url)
    assertTrue(backend.searched)
  }

  @Test
  fun `discoverSourceOrder sorts sources and recommendGroups while keeping unlisted order`() = runTest {
    val backend = FakeMultiSourceBackend()
    val orderStore = FakeStore(listOf("podcast:rss", "jdr:demo"))
    val service = OnlineSourceService(
      FakeStore(false),
      FakeStore(""),
      FakeStore(""),
      FakeStore(""),
      FakeBooksStore(),
      chapterStore,
      coverStore,
      OkHttpClient(),
      mockk(relaxed = false),
      dispatcherProvider,
      setOf(backend),
      orderStore,
      FakeStore(emptyList()),
    )

    assertEquals(
      listOf("podcast:rss", "jdr:demo", "jdr:extra"),
      service.sources().map { it.name },
    )
    assertEquals(
      listOf("podcast:rss", "jdr:demo", "jdr:demo", "jdr:extra"),
      service.recommendGroups().map { it.source },
    )
    assertEquals(
      listOf("g_rss", "g1", "g2", "g_extra"),
      service.recommendGroups().map { it.groupId },
    )

    service.setDiscoverSourceOrder(listOf("jdr:extra", "jdr:demo"))
    assertEquals(
      listOf("jdr:extra", "jdr:demo", "podcast:rss"),
      service.sources().map { it.name },
    )

    assertEquals(
      listOf(OnlineChapter(id = "c1_fresh", title = "更新章节", order = 1)),
      service.refreshChapters("jdr:demo", "b1"),
    )
    assertTrue(backend.refreshed)
  }

  @Test
  fun `paged source loads one batch at tail and bounds its window`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    var calls = 0
    var failNext = false
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      if (failNext) {
        failNext = false
        error("temporary failure")
      }
      calls++
      val page = thirdArg<Int>()
      assertEquals(30, arg<Int>(3))
      OnlineChapterPage((1..30).map { OnlineChapter("c${(page - 1) * 30 + it}", "Track", order = (page - 1) * 30 + it) }, "$page")
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    var window = paged.chapters("jdr:demo", "b")
    assertEquals(30, window.size)
    assertEquals(window, paged.chapters("jdr:demo", "b"))
    assertEquals(1, calls)
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c1", window))
    failNext = true
    assertFailsWith<IllegalStateException> { paged.extendChapterWindow("jdr:demo", "b", "c30", window) }
    window = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c30", window))
    assertEquals("c31", window[30].id)
    repeat(5) {
      val current = window.last().id
      window = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", current, window))
      assertTrue(window.any { it.id == current })
      assertTrue(window.size <= 120)
      assertEquals(window.size, window.distinctBy { it.id }.size)
    }
    assertEquals(window, paged.refreshChapters("jdr:demo", "b"))
    assertEquals(7, calls)
  }

  @Test
  fun `reloading paged window bypasses cached window and resets cursor`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    val requests = mutableListOf<Pair<Int, String?>>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      val cursor = arg<String?>(4)
      requests += page to cursor
      when {
        page == 1 && requests.size == 1 ->
          OnlineChapterPage((1..30).map { OnlineChapter("c$it", "Old $it", order = it) }, "old-next")
        page == 1 ->
          OnlineChapterPage((1..30).map { OnlineChapter("fresh$it", "New $it", order = it) }, "fresh-next")
        cursor == "fresh-next" ->
          OnlineChapterPage((31..60).map { OnlineChapter("fresh$it", "New $it", order = it) }, null)
        else -> OnlineChapterPage((31..60).map { OnlineChapter("c$it", "Old $it", order = it) }, null)
      }
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )

    val cached = paged.chapters("jdr:demo", "b")
    assertEquals("c1", cached.first().id)
    val fresh = paged.reloadPagedChapterWindow("jdr:demo", "b")

    assertEquals("fresh1", fresh.first().id)
    assertEquals(listOf<Pair<Int, String?>>(1 to null, 1 to null), requests)
    val extended = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "fresh30", fresh))
    assertEquals("fresh31", extended[30].id)
    assertEquals(2 to "fresh-next", requests.last())
  }

  @Test
  fun `failed paged window reload keeps the previous window and cursor`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    var reload = false
    val cursors = mutableListOf<String?>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      val cursor = arg<String?>(4)
      cursors += cursor
      if (page == 1 && reload) error("network down")
      if (page == 1) {
        OnlineChapterPage((1..30).map { OnlineChapter("c$it", "Old $it", order = it) }, "old-next")
      } else {
        OnlineChapterPage((31..60).map { OnlineChapter("c$it", "Old $it", order = it) }, null)
      }
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val cached = paged.chapters("jdr:demo", "b")
    reload = true
    assertFailsWith<IllegalStateException> { paged.reloadPagedChapterWindow("jdr:demo", "b") }
    reload = false

    val extended = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c30", cached))
    assertEquals("c31", extended[30].id)
    assertEquals("old-next", cursors.last())
  }

  @Test
  fun `concurrent window requests do not repeat a page and null cursor stops loading`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    val requestedPages = mutableListOf<Int>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      requestedPages += page
      OnlineChapterPage((1..30).map { OnlineChapter("c${(page - 1) * 30 + it}", "Track") }, if (page == 1) "next" else null)
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val first = paged.chapters("jdr:demo", "b")
    val results = List(2) { async { paged.extendChapterWindow("jdr:demo", "b", "c30", first) } }.awaitAll()
    assertEquals(1, results.count { it != null })
    assertEquals(listOf(1, 2), requestedPages)
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c60"))
    assertEquals(listOf(1, 2), requestedPages)
  }

  @Test
  fun `cold finite paging skips historical first pages but streams append fresh recommendations`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    val pages = mutableListOf<Int>()
    var stream = false
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      pages += page
      OnlineChapterPage(
        (1..30).map {
          val order = (page - 1) * 30 + it
          OnlineChapter("c$order", "Track", order = order)
        },
        "$page",
        isStream = stream,
      )
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val known = (121..240).map { OnlineChapter("c$it", "Track", order = it) }
    repeat(8) { assertNull(paged.extendChapterWindow("jdr:demo", "finite", "c240", known)) }
    val next = assertNotNull(paged.extendChapterWindow("jdr:demo", "finite", "c240", known))
    assertEquals((151..270).map { "c$it" }, next.map { it.id })
    assertEquals((1..9).toList(), pages)
    stream = true
    val radio = assertNotNull(paged.extendChapterWindow("jdr:demo", "radio", "c240", known))
    assertEquals("c1", radio[90].id)
    assertEquals("c240", radio[89].id)
  }

  @Test
  fun `blocked page neither stalls another book nor repopulates invalidated sessions`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      if (secondArg<String>() == "a" && thirdArg<Int>() == 2) {
        started.complete(Unit)
        release.await()
      }
      OnlineChapterPage(listOf(OnlineChapter("c${thirdArg<Int>()}", "Track", order = thirdArg())), "next")
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val first = paged.chapters("jdr:demo", "a")
    val pending = async { paged.extendChapterWindow("jdr:demo", "a", "c1", first) }
    started.await()
    val other = async { paged.chapters("jdr:demo", "b") }
    testScheduler.runCurrent()
    paged.invalidateChapters("jdr:demo", "a")
    release.complete(Unit)
    assertTrue(other.isCompleted)
    assertNull(pending.await())
    assertEquals(first, paged.chapters("jdr:demo", "a"))
  }

  @Test
  fun `empty first page is retryable and never caches a permanently empty window`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions()
    var attempts = 0
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      attempts++
      if (attempts == 1) {
        OnlineChapterPage(emptyList(), "more")
      } else {
        OnlineChapterPage(listOf(OnlineChapter("c1", "Track", order = 1)), "next")
      }
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    assertFailsWith<OnlineSourceException> { paged.chapters("jdr:demo", "b") }
    assertEquals("c1", paged.chapters("jdr:demo", "b").single().id)
    assertEquals("c1", paged.refreshChapters("jdr:demo", "b").single().id)
    assertEquals(2, attempts)
  }

  @Test
  fun `legacy backend uses default chapter paging options without opting in`() = runTest {
    val backend = FakeExtensionBackend()
    assertEquals(OnlineChapterPagingOptions(30, 5), backend.chapterPagingOptions("jdr:demo"))
    assertEquals(false, backend.supportsChapterPaging("jdr:demo"))
  }

  @Test
  fun `single song batches disable prefetch but forced next advances until cursor end`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions(1, 0)
    val requests = mutableListOf<Triple<Int, Int, String?>>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      requests += Triple(page, arg<Int>(3), arg<String?>(4))
      OnlineChapterPage(listOf(OnlineChapter("c$page", "Track", order = page)), if (page < 3) "cursor$page" else null)
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    var window = paged.chapters("jdr:demo", "b")
    assertEquals(listOf("c1"), window.map { it.id })
    repeat(3) { assertNull(paged.extendChapterWindow("jdr:demo", "b", "c1", window)) }
    assertEquals(listOf(Triple<Int, Int, String?>(1, 1, null)), requests)
    window = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c1", window, force = true))
    assertEquals(listOf("c1", "c2"), window.map { it.id })
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c1", window, force = true))
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c2", window))
    assertEquals(2, requests.size)
    window = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c2", window, force = true))
    assertEquals(listOf("c1", "c2", "c3"), window.map { it.id })
    repeat(3) { assertNull(paged.extendChapterWindow("jdr:demo", "b", "c3", window, force = true)) }
    assertEquals(listOf(Triple(1, 1, null), Triple(2, 1, "cursor1"), Triple(3, 1, "cursor2")), requests)
  }

  @Test
  fun `configured prefetch distance loads at boundary while force requires tail`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions(4, 1)
    val sizes = mutableListOf<Int>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      val size = arg<Int>(3)
      sizes += size
      OnlineChapterPage((1..size).map { OnlineChapter("c${(page - 1) * size + it}", "Track", order = (page - 1) * size + it) }, "next")
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val window = paged.chapters("jdr:demo", "b")
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "missing", window, force = true))
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c2", window))
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c3", window, force = true))
    assertEquals(listOf(4), sizes)
    assertEquals(8, assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c3", window)).size)
    assertEquals(listOf(4, 4), sizes)
  }

  @Test
  fun `maximum batch and prefetch preserve every successor before advancing cursor`() = runTest {
    val backend = mockk<ExtensionOnlineSource>()
    coEvery { backend.handles(any()) } returns true
    coEvery { backend.supportsChapterPaging(any()) } returns true
    coEvery { backend.chapterPagingOptions(any()) } returns OnlineChapterPagingOptions(100, 100)
    val requests = mutableListOf<Pair<Int, String?>>()
    coEvery { backend.chapterPage(any(), any(), any(), any(), any()) } coAnswers {
      val page = thirdArg<Int>()
      assertEquals(100, arg<Int>(3))
      requests += page to arg<String?>(4)
      OnlineChapterPage(
        (1..100).map {
          val order = (page - 1) * 100 + it
          OnlineChapter("c$order", "Track", order = order)
        },
        "cursor$page",
      )
    }
    val paged = OnlineSourceService(
      FakeStore(false), FakeStore(""), FakeStore(""), FakeStore(""), FakeBooksStore(),
      chapterStore, coverStore, OkHttpClient(), mockk(), dispatcherProvider, setOf(backend),
    )
    val first = paged.chapters("jdr:demo", "b")
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c1", first))
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c80", first))
    assertEquals(listOf<Pair<Int, String?>>(1 to null), requests)
    val second = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c81", first))
    assertEquals((81..200).map { "c$it" }, second.map { it.id })
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c101", second))
    assertNull(paged.extendChapterWindow("jdr:demo", "b", "c180", second))
    assertEquals(listOf(1 to null, 2 to "cursor1"), requests)
    val third = assertNotNull(paged.extendChapterWindow("jdr:demo", "b", "c181", second))
    assertEquals((181..300).map { "c$it" }, third.map { it.id })
    assertEquals(listOf(1 to null, 2 to "cursor1", 3 to "cursor2"), requests)
  }

  private class FakeExtensionBackend : ExtensionOnlineSource {

    var searched = false

    override fun handles(source: String): Boolean = source.startsWith("jdr:")

    override suspend fun hasEnabledSources(): Boolean = true

    override suspend fun enabledSourceInfos(): List<OnlineSourceInfo> =
      listOf(OnlineSourceInfo(name = "jdr:demo", displayName = "演示源", enabled = true))

    override suspend fun search(
      source: String,
      keyword: String,
    ): List<OnlineSearchResult> {
      searched = true
      return listOf(OnlineSearchResult(source = source, bookId = "b1", title = "书"))
    }

    override suspend fun chapters(
      source: String,
      bookId: String,
    ): List<OnlineChapter> = listOf(OnlineChapter(id = "c1", title = "第1集", order = 1))

    override suspend fun resolveDirectUrl(
      source: String,
      bookId: String,
      chapterId: String,
      order: Int?,
    ): ResolvedStream = ResolvedStream("https://audio.example.com/a.mp3")
  }

  private class FakeMultiSourceBackend : ExtensionOnlineSource {

    var refreshed = false

    override fun handles(source: String): Boolean = source.startsWith("jdr:") || source == "podcast:rss"

    override suspend fun hasEnabledSources(): Boolean = true

    override suspend fun enabledSourceInfos(): List<OnlineSourceInfo> = listOf(
      OnlineSourceInfo(name = "jdr:demo", displayName = "演示源", enabled = true),
      OnlineSourceInfo(name = "jdr:extra", displayName = "扩展源", enabled = true),
      OnlineSourceInfo(name = "podcast:rss", displayName = "播客 / RSS", enabled = true),
    )

    override suspend fun recommendGroups(): List<OnlineRecommendGroup> = listOf(
      OnlineRecommendGroup(source = "jdr:demo", sourceName = "演示源", groupId = "g1", name = "热门"),
      OnlineRecommendGroup(source = "jdr:demo", sourceName = "演示源", groupId = "g2", name = "最新"),
      OnlineRecommendGroup(source = "jdr:extra", sourceName = "扩展源", groupId = "g_extra", name = "推荐"),
      OnlineRecommendGroup(source = "podcast:rss", sourceName = "播客 / RSS", groupId = "g_rss", name = "已订阅"),
    )

    override suspend fun search(
      source: String,
      keyword: String,
    ): List<OnlineSearchResult> = emptyList()

    override suspend fun chapters(
      source: String,
      bookId: String,
    ): List<OnlineChapter> = listOf(OnlineChapter(id = "c1", title = "第1集", order = 1))

    override suspend fun refreshChapters(
      source: String,
      bookId: String,
    ): List<OnlineChapter> {
      refreshed = true
      return listOf(OnlineChapter(id = "c1_fresh", title = "更新章节", order = 1))
    }

    override suspend fun resolveDirectUrl(
      source: String,
      bookId: String,
      chapterId: String,
      order: Int?,
    ): ResolvedStream = ResolvedStream("https://audio.example.com/a.mp3")
  }

  private class FakeStore<T>(initial: T) : DataStore<T> {
    private val state = MutableStateFlow(initial)
    override val data: Flow<T> = state
    override suspend fun updateData(transform: suspend (T) -> T): T {
      val next = transform(state.value)
      state.value = next
      return next
    }
  }

  private class FakeBooksStore : DataStore<List<OnlineBook>> {
    private val state = MutableStateFlow(emptyList<OnlineBook>())
    override val data: Flow<List<OnlineBook>> = state
    override suspend fun updateData(transform: suspend (List<OnlineBook>) -> List<OnlineBook>): List<OnlineBook> {
      val next = transform(state.value)
      state.value = next
      return next
    }
  }
}
