package voice.core.online

import androidx.datastore.core.DataStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.online.ResolvedStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

class OnlinePlaybackCatalogTest {

  private val service = mockk<OnlineSourceService>()
  private val chapterStore = OnlineChapterStore(createTempDirectory("online-chapters").toFile())
  private val catalog = OnlinePlaybackCatalog(service, FakeBooksStore(), chapterStore)

  init {
    coEvery { service.supportsChapterPaging(any()) } returns false
  }

  private fun shelfBook() = OnlineBook(
    source = SOURCE,
    bookId = BOOK_ID,
    title = "凡人修仙传",
    author = "忘语",
    chapters = listOf(
      OnlineChapter(id = "c1", title = "第1集 二愣子", durationSeconds = 1800),
      OnlineChapter(id = "c2", title = "第2集 青牛镇", durationSeconds = 1750),
      OnlineChapter(id = "c3", title = "第3集", durationSeconds = 0),
    ),
  )

  private fun bookId(): BookId = BookId(OnlineUri.buildBookUri(SOURCE, BOOK_ID))

  @Test
  fun `resetting a session announces the key so the player can drop its playlist`() = runTest {
    val resets = mutableListOf<String>()
    backgroundScope.launch { catalog.sessionResets.collect { resets += it } }
    testScheduler.runCurrent() // the collector must subscribe before the emit
    catalog.resetSessionPosition(shelfBook().key)
    testScheduler.runCurrent()
    assertEquals(listOf(shelfBook().key), resets)
    // the player side resolves the key it holds through this lookup
    assertEquals(shelfBook().key, catalog.keyOf(bookId()))
    assertEquals(null, catalog.keyOf(BookId("https://example.com/a")))
  }

  @Test
  fun `stale position reports cannot overwrite a restore until the player resets`() = runTest {
    val store = FakeBooksStore(listOf(shelfBook().copy(currentChapterId = "c2", positionMs = 42_000L)))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    backgroundScope.launch { catalog.sessionResets.collect {} }
    testScheduler.runCurrent()

    catalog.resetSessionPosition("A::$BOOK_ID")
    // the old player is still on c3 while it tears down: this must not win
    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")),
      positionMs = 5_000L,
    )
    catalog.flushPositions(bookId())
    assertEquals("c2", store.data.first().single().currentChapterId)
    assertEquals(42_000L, store.data.first().single().positionMs)

    catalog.acknowledgeSessionReset("A::$BOOK_ID")
    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")),
      positionMs = 5_000L,
    )
    catalog.flushPositions(bookId())
    assertEquals("c3", store.data.first().single().currentChapterId)
    assertEquals(5_000L, store.data.first().single().positionMs)
  }

  @Test
  fun `book uri round trip`() {
    val uri = OnlineUri.buildBookUri("A", "abc/42")
    assertEquals(OnlineBookRef("A", "abc/42"), OnlineUri.parseBookUri(uri))
  }

  @Test
  fun `chapter paging capability follows online source and rejects local books`() = runTest {
    assertFalse(catalog.supportsChapterPaging(bookId()))
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    assertTrue(catalog.supportsChapterPaging(bookId()))
    assertFalse(catalog.supportsChapterPaging(BookId("content://media/1")))
    coVerify(exactly = 2) { val _ = service.supportsChapterPaging(SOURCE) }
  }

  @Test
  fun `chapter windows update stashed playback and announce a new playlist`() = runTest {
    val initial = shelfBook()
    coEvery { service.shelfBook(initial.key) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    val current = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3"))
    val expanded = initial.chapters + OnlineChapter(id = "c4", title = "Fourth")
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters) } returns expanded

    catalog.ensureChapterWindow(bookId(), current)

    assertEquals(expanded, chapterStore.chapters(initial.key))
    assertEquals(1, catalog.chapterWindowsVersion.value)
    assertEquals(
      listOf("c1", "c2", "c3", "c4"),
      assertNotNull(catalog.book(bookId())).chapters.map { OnlineUri.parse(it.id.value)?.chapterId },
    )
  }

  @Test
  fun `manual next on another book completes while a prefetch is suspended`() = runTest {
    val initial = shelfBook()
    val other = initial.copy(bookId = "other")
    coEvery { service.shelfBook(any()) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    catalog.stashForPlayback(other)
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters) } coAnswers {
      started.complete(Unit)
      release.await()
      null
    }
    coEvery { service.extendChapterWindow(SOURCE, "other", "c3", other.chapters, true) } returns null
    val pending = async { catalog.ensureChapterWindow(bookId(), ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3"))) }
    started.await()
    try {
      withContext(Dispatchers.Default) {
        kotlinx.coroutines.withTimeout(5_000) {
          catalog.ensureChapterWindow(
            BookId(OnlineUri.buildBookUri(SOURCE, "other")),
            ChapterId(OnlineUri.build(SOURCE, "other", "c3")),
            true,
          )
        }
      }
      coVerify(exactly = 1) { val _ = service.extendChapterWindow(SOURCE, "other", "c3", other.chapters, true) }
    } finally {
      release.complete(Unit)
    }
    pending.await()
  }

  @Test
  fun `late window after session reset cannot recreate removed chapters`() = runTest {
    val initial = shelfBook()
    coEvery { service.shelfBook(initial.key) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters) } coAnswers {
      started.complete(Unit)
      release.await()
      initial.chapters + OnlineChapter("c4", "Late")
    }
    val pending = async { catalog.ensureChapterWindow(bookId(), ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3"))) }
    started.await()
    catalog.resetSessionPosition(initial.key)
    chapterStore.remove(initial.key)
    release.complete(Unit)
    pending.await()
    assertTrue(chapterStore.chapters(initial.key).isEmpty())
    assertEquals(0, catalog.chapterWindowsVersion.value)
  }

  @Test
  fun `forced chapter windows forward force and still return Unit`() = runTest {
    val initial = shelfBook()
    coEvery { service.shelfBook(initial.key) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters, true) } returns null

    val result: Unit = catalog.ensureChapterWindow(bookId(), ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")), force = true)

    assertEquals(Unit, result)
    coVerify(exactly = 1) { val _ = service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters, true) }
    assertEquals(0, catalog.chapterWindowsVersion.value)
  }

  @Test
  fun `reported chapter window failures reach playback errors`() = runTest {
    val initial = shelfBook()
    coEvery { service.shelfBook(initial.key) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    val failure = IllegalStateException("操作频繁，请稍候再试")
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters, true) } throws failure
    val reported = async(start = CoroutineStart.UNDISPATCHED) { catalog.playbackErrors.first() }

    val thrown = assertFailsWith<IllegalStateException> {
      catalog.ensureChapterWindowForPlayback(bookId(), ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")), force = true)
    }

    assertSame(failure, thrown)
    val error = reported.await()
    assertEquals(bookId().value, error.bookUri)
    assertEquals("c3", error.chapterId)
    assertEquals(OnlinePlaybackErrorKind.CONTENT, error.kind)
    assertEquals("操作频繁，请稍候再试", error.detail)
  }

  @Test
  fun `silent chapter window failures stay off the playback error channel`() = runTest {
    val initial = shelfBook()
    coEvery { service.shelfBook(initial.key) } returns null
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    catalog.stashForPlayback(initial)
    coEvery { service.extendChapterWindow(SOURCE, BOOK_ID, "c3", initial.chapters, true) } throws IllegalStateException("offline")
    val reported = async(start = CoroutineStart.UNDISPATCHED) {
      withTimeoutOrNull(100) { catalog.playbackErrors.first() }
    }

    assertFailsWith<IllegalStateException> {
      catalog.ensureChapterWindow(bookId(), ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")), force = true)
    }

    assertNull(reported.await())
  }

  @Test
  fun `chapter windows reject a chapter belonging to another book`() = runTest {
    catalog.ensureChapterWindow(bookId(), ChapterId(OnlineUri.build(SOURCE, "different", "c1")))
    coVerify(exactly = 0) { val _ = service.extendChapterWindow(any(), any(), any(), any(), any()) }
    assertEquals(0, catalog.chapterWindowsVersion.value)
  }

  @Test
  fun `non online uris do not parse as book`() {
    assertNull(OnlineUri.parseBookUri("https://example.com/a"))
    assertNull(OnlineUri.parseBookUri("online://play?s=A&b=42&c=1"))
    assertNull(OnlineUri.parseBookUri("online://book/A"))
  }

  @Test
  fun `isOnlineBookId only accepts online book uris`() {
    assertTrue(catalog.isOnlineBookId(bookId()))
    assertFalse(catalog.isOnlineBookId(BookId("content://media/1")))
  }

  @Test
  fun `synthesizes a book with online chapter uris`() = runTest {
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook()

    val book = assertNotNull(catalog.book(bookId()))
    assertEquals("凡人修仙传", book.content.name)
    assertEquals("忘语", book.content.author)
    assertEquals(3, book.chapters.size)
    assertEquals(
      OnlineUri.build(SOURCE, BOOK_ID, "c1"),
      book.content.currentChapter.value,
    )
    assertEquals(1_800_000L, book.chapters[0].duration)
    assertEquals(0L, book.chapters[2].duration)
    assertEquals(listOf("c1", "c2", "c3"), book.chapters.map { OnlineUri.parse(it.id.value)?.chapterId })
    assertEquals(Long.MAX_VALUE, book.chapters[2].chapterMarks.single().endMs)
    assertEquals(0L, book.content.positionInChapter)
  }

  @Test
  fun `a chapter list fetched from the source is stored for the next start`() = runTest {
    // a book restored from a backup: the record carries metadata only and the
    // chapter list of this device was never fetched
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook().copy(chapters = emptyList())
    coEvery { service.chapters(SOURCE, BOOK_ID) } returns shelfBook().chapters

    assertNotNull(catalog.book(bookId()))
    // without the stored list every cold start went back to the source, and
    // the player showed its loading screen for as long as that took
    assertEquals(shelfBook().chapters, chapterStore.chapters("A::$BOOK_ID"))

    // next start: the disk answers, the source is not asked a second time
    val nextStart = OnlinePlaybackCatalog(service, FakeBooksStore(), chapterStore)
    assertEquals(3, assertNotNull(nextStart.book(bookId())).chapters.size)
    coVerify(exactly = 1) { val _ = service.chapters(SOURCE, BOOK_ID) }
  }

  @Test
  fun `starts at the requested chapter`() = runTest {
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook()
    catalog.requestStartAt(SOURCE, BOOK_ID, "c2")

    val book = assertNotNull(catalog.book(bookId()))
    assertEquals(OnlineUri.build(SOURCE, BOOK_ID, "c2"), book.content.currentChapter.value)
    assertEquals(0L, book.content.positionInChapter)
  }

  @Test
  fun `returns null for non online book ids and unknown shelf entries`() = runTest {
    coEvery { service.shelfBook(any()) } returns null

    assertNull(catalog.book(BookId("content://media/1")))
    assertNull(catalog.book(bookId()))
    assertNull(catalog.content(bookId()))
  }

  @Test
  fun `search stashed book plays without a shelf entry`() = runTest {
    coEvery { service.shelfBook(any()) } returns null
    catalog.stashForPlayback(shelfBook().copy(cover = "https://example.com/cover.jpg"))

    // both the player and the player screen assemble the book: the stash
    // must survive the first assembly
    assertNotNull(catalog.book(bookId()))
    val book = assertNotNull(catalog.book(bookId()))
    assertEquals(3, book.chapters.size)
    assertEquals("https://example.com/cover.jpg", catalog.onlineCover(bookId()))
  }

  @Test
  fun `shelf book hands its local cover file to the content`() = runTest {
    val cover = createTempDirectory("online-cover").resolve("cover.img").toFile()
    cover.writeBytes(byteArrayOf(1, 2, 3))
    coEvery { service.shelfBook(any()) } returns shelfBook().copy(cover = cover.toURI().toString())

    // every MediaItem carries the artwork of the content, so a book assembled
    // without it produced chapters the media session advertised as coverless
    assertEquals(cover, assertNotNull(catalog.book(bookId())).content.cover)
  }

  @Test
  fun `a remote cover stays out of the content`() = runTest {
    coEvery { service.shelfBook(any()) } returns shelfBook()
      .copy(cover = "https://example.com/cover.jpg")

    // the session can only hand the system a uri it can read: a remote url
    // would be fetched by the notification loader without the source headers
    assertNull(assertNotNull(catalog.book(bookId())).content.cover)
  }

  @Test
  fun `shelf book wins over a stale search stash`() = runTest {
    coEvery { service.shelfBook(any()) } returns shelfBook().copy(title = "书架上的新版")
    catalog.stashForPlayback(shelfBook().copy(title = "搜索时的旧版"))

    assertEquals("书架上的新版", assertNotNull(catalog.book(bookId())).content.name)
  }

  @Test
  fun `measured durations are keyed by source`() = runTest {
    coEvery { service.shelfBook(any()) } returns null
    val thirdPartyId = BookId(OnlineUri.buildBookUri("A", BOOK_ID))
    catalog.stashForPlayback(shelfBook().copy(source = "A", cover = "https://example.com/a.jpg"))

    // a measurement for source B must not leak into source A books
    catalog.recordMeasuredDuration("B", BOOK_ID, "c3", 120_000L)
    assertEquals(0L, assertNotNull(catalog.book(thirdPartyId)).chapters[2].duration)

    catalog.recordMeasuredDuration("A", BOOK_ID, "c3", 90_000L)
    catalog.stashForPlayback(shelfBook().copy(source = "A"))
    assertEquals(90_000L, assertNotNull(catalog.book(thirdPartyId)).chapters[2].duration)
  }

  @Test
  fun `resolved stream urls are reused until they are invalidated`() = runTest {
    // the player re-opens the stream on every seek: asking the source again
    // would stall the chapter the user is already listening to
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } returns ResolvedStream(STREAM_URL)

    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    coVerify(exactly = 1) { val _ = service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) }

    // a signed link the server rejects is dropped, so the next resolve is fresh
    assertTrue(catalog.invalidateStreamUrl(ref))
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    coVerify(exactly = 2) {
      val _ = service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null)
    }
    // always true: the data source retries once even when nothing was cached
    assertTrue(catalog.invalidateStreamUrl(OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "unknown")))
  }

  @Test
  fun `resolve hands the persisted chapter order to the source`() = runTest {
    // 源在 chapters 阶段声明的 order（懒人源里就是"第几集"）只活在进程内 LRU
    // 里，冷启动就没了；源只能自己从头翻页找集号，第 N 集要 ceil(N/50) 次
    // 串行请求。App 本来就持久化着这个序号，必须显式传回去。
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook().copy(
      chapters = listOf(OnlineChapter(id = "c1", title = "第1集", order = 7)),
    )
    assertNotNull(catalog.book(bookId()))
    coEvery { service.resolveDirectUrl(SOURCE, BOOK_ID, "c1", 7) } returns ResolvedStream(STREAM_URL)

    val ref = OnlineChapterRef(SOURCE, BOOK_ID, "c1")
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    coVerify(exactly = 1) { val _ = service.resolveDirectUrl(SOURCE, BOOK_ID, "c1", 7) }
  }

  @Test
  fun `resolve omits the order when the source never declared one`() = runTest {
    // order == 0 表示源没给过序号：硬塞一个下去只会误导源，宁可不传
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook()
    assertNotNull(catalog.book(bookId()))
    coEvery { service.resolveDirectUrl(SOURCE, BOOK_ID, "c1", null) } returns ResolvedStream(STREAM_URL)

    val ref = OnlineChapterRef(SOURCE, BOOK_ID, "c1")
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    coVerify(exactly = 1) { val _ = service.resolveDirectUrl(SOURCE, BOOK_ID, "c1", null) }
  }

  @Test
  fun `content skips building chapter rows`() = runTest {
    coEvery { service.shelfBook("A::$BOOK_ID") } returns shelfBook()
    val content = assertNotNull(catalog.content(bookId()))
    assertEquals("凡人修仙传", content.name)
    assertEquals(3, content.chapters.size)
    assertEquals(OnlineUri.build(SOURCE, BOOK_ID, "c1"), content.currentChapter.value)
  }

  @Test
  fun `concurrent resolves of the same chapter share one source call`() = runTest {
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    var calls = 0
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } coAnswers {
      calls++
      started.complete(Unit)
      release.await()
      ResolvedStream(STREAM_URL)
    }

    // stay on the test scheduler: Dispatchers.Default + runTest can leave the
    // suite waiting on non-deterministic thread hand-offs under CI load
    val first = async { catalog.resolveStreamUrl(ref) }
    started.await()
    val second = async { catalog.resolveStreamUrl(ref) }
    // give the second caller a moment to attach to the in-flight deferred
    yield()
    release.complete(Unit)

    assertEquals(STREAM_URL, first.await()?.url)
    assertEquals(STREAM_URL, second.await()?.url)
    assertEquals(1, calls)
  }

  @Test
  fun `replacement player load survives cancellation of the original loader`() = runTest {
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    var calls = 0
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } coAnswers {
      if (++calls == 1) {
        started.complete(Unit)
        kotlinx.coroutines.awaitCancellation()
      }
      ResolvedStream(STREAM_URL)
    }
    val original = async { catalog.resolveStreamForPlayback(ref) }
    started.await()
    val replacement = async { catalog.resolveStreamForPlayback(ref) }
    val another = async { catalog.resolveStreamUrl(ref) }
    testScheduler.runCurrent()
    assertEquals(1, calls)
    original.cancel()
    assertEquals(StreamResolution.Success(ResolvedStream(STREAM_URL)), replacement.await())
    assertEquals(STREAM_URL, another.await()?.url)
    assertEquals(2, calls)
  }

  @Test
  fun `invalidate prevents a racing resolve from re-caching a rejected url`() = runTest {
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } coAnswers {
      started.complete(Unit)
      release.await()
      ResolvedStream("https://cdn.example.com/rejected.mp3")
    }

    val slow = async { catalog.resolveStreamUrl(ref) }
    started.await()
    // data source rejected the url while resolve is still finishing
    assertTrue(catalog.invalidateStreamUrl(ref))
    release.complete(Unit)
    assertEquals("https://cdn.example.com/rejected.mp3", slow.await()?.url)

    // next resolve must hit the source again instead of serving the rejected url
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } returns ResolvedStream(STREAM_URL)
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)
    coVerify(atLeast = 2) {
      val _ = service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null)
    }
  }

  @Test
  fun `the resolving state is reported per book`() = runTest {
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    var resolvingWhileRunning: Set<String>? = null
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } coAnswers {
      resolvingWhileRunning = catalog.resolvingBooks.value
      ResolvedStream(STREAM_URL)
    }

    assertTrue(catalog.resolvingBooks.value.isEmpty())
    assertEquals(STREAM_URL, catalog.resolveStreamUrl(ref)?.url)

    assertEquals(
      expected = setOf(OnlineUri.buildBookUri(THIRD_PARTY_SOURCE, BOOK_ID)),
      actual = resolvingWhileRunning,
    )
    assertTrue(catalog.resolvingBooks.value.isEmpty())
  }

  @Test
  fun `a failed resolve clears the resolving state again`() = runTest {
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } returns null

    assertNull(catalog.resolveStreamUrl(OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")))
    assertTrue(catalog.resolvingBooks.value.isEmpty())
  }

  @Test
  fun `a cache resolve keeps what the source said`() = runTest {
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } throws
      OnlineSourceException(
        message = "同一IP每 30 秒仅可请求 1 次音频，请 26 秒后再试",
        httpStatusCode = 429,
        retryAfterMs = 26_000L,
      )
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c2", null) } returns null

    // the sheet shows this verbatim, so the resolve must not collapse it to null
    val resolution = catalog.resolveStreamDetail(OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1"))
    assertIs<StreamResolution.Failure>(resolution)
    assertEquals(OnlinePlaybackErrorKind.NETWORK, resolution.kind)
    assertEquals("同一IP每 30 秒仅可请求 1 次音频，请 26 秒后再试", resolution.detail)
    assertEquals(429, resolution.httpStatusCode)
    assertEquals(26_000L, resolution.retryAfterMs)

    // a source that says nothing leaves no app-invented text behind
    val silent = catalog.resolveStreamDetail(OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c2"))
    assertIs<StreamResolution.Failure>(silent)
    assertEquals(OnlinePlaybackErrorKind.CONTENT, silent.kind)
    assertNull(silent.detail)
  }

  @Test
  fun `playback resolve reports and preserves rate limit status`() = runTest {
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } throws
      OnlineSourceException("HTTP 429", httpStatusCode = 429, retryAfterMs = 5_000L)
    val reportedError = async { catalog.playbackErrors.first() }
    yield()

    val resolution = catalog.resolveStreamForPlayback(OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1"))
    val failure = assertIs<StreamResolution.Failure>(resolution)

    assertEquals(429, failure.httpStatusCode)
    assertEquals(5_000L, failure.retryAfterMs)
    val reported = reportedError.await()
    assertEquals(OnlinePlaybackErrorKind.NETWORK, reported.kind)
    assertEquals("HTTP 429", reported.detail)
  }

  @Test
  fun `a cache resolve and a playback resolve share one flight`() = runTest {
    val ref = OnlineChapterRef(THIRD_PARTY_SOURCE, BOOK_ID, "c1")
    val started = kotlinx.coroutines.CompletableDeferred<Unit>()
    val release = kotlinx.coroutines.CompletableDeferred<Unit>()
    var calls = 0
    coEvery { service.resolveDirectUrl(THIRD_PARTY_SOURCE, BOOK_ID, "c1", null) } coAnswers {
      calls++
      started.complete(Unit)
      release.await()
      ResolvedStream(STREAM_URL)
    }

    // playback asks first, the manual cache attaches to the same run: one
    // round trip, not two downloads of the same chapter
    val playback = async { catalog.resolveStreamUrl(ref) }
    started.await()
    val cache = async { catalog.resolveStreamDetail(ref) }
    yield()
    release.complete(Unit)

    assertEquals(STREAM_URL, playback.await()?.url)
    assertEquals(STREAM_URL, assertIs<StreamResolution.Success>(cache.await()).stream.url)
    assertEquals(1, calls)
  }

  @Test
  fun `a persisted shelf position resumes the book`() = runTest {
    coEvery { service.shelfBook("A::$BOOK_ID") } returns
      shelfBook().copy(currentChapterId = "c2", positionMs = 42_000L)
    val catalog = OnlinePlaybackCatalog(service, FakeBooksStore(), chapterStore)

    val book = assertNotNull(catalog.book(bookId()))
    assertEquals(OnlineUri.build(SOURCE, BOOK_ID, "c2"), book.content.currentChapter.value)
    assertEquals(42_000L, book.content.positionInChapter)
  }

  @Test
  fun `a session position wins over the persisted one`() = runTest {
    coEvery { service.shelfBook("A::$BOOK_ID") } returns
      shelfBook().copy(currentChapterId = "c2", positionMs = 42_000L)
    val catalog = OnlinePlaybackCatalog(service, FakeBooksStore(), chapterStore)

    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")),
      positionMs = 5_000L,
    )

    val book = assertNotNull(catalog.book(bookId()))
    assertEquals(OnlineUri.build(SOURCE, BOOK_ID, "c3"), book.content.currentChapter.value)
    assertEquals(5_000L, book.content.positionInChapter)
  }

  @Test
  fun `updatePosition persists to the shelf entry`() = runTest {
    val store = FakeBooksStore(listOf(shelfBook()))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)

    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c2")),
      positionMs = 42_000L,
    )

    awaitStoreChapter(store, "c2")
    val stored = store.data.first().single()
    assertEquals("c2", stored.currentChapterId)
    assertEquals(42_000L, stored.positionMs)
  }

  @Test
  fun `a chapter change persists immediately without waiting for the interval`() = runTest {
    val store = FakeBooksStore(listOf(shelfBook()))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)

    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c2")),
      positionMs = 1_000L,
    )
    awaitStoreChapter(store, "c2")

    catalog.updatePosition(
      bookId = bookId(),
      chapterId = ChapterId(OnlineUri.build(SOURCE, BOOK_ID, "c3")),
      positionMs = 2_000L,
    )
    awaitStoreChapter(store, "c3")
  }

  @Test
  fun `localBook shows the persisted progress`() {
    val book = catalog.localBook(
      shelfBook().copy(currentChapterId = "c2", positionMs = 42_000L),
    )
    assertEquals(OnlineUri.build(SOURCE, BOOK_ID, "c2"), book.content.currentChapter.value)
    assertEquals(42_000L, book.content.positionInChapter)
  }

  @Test
  fun `localBook reuses the built shelf book until the record or chapters change`() {
    val book = shelfBook()
    val chapters = book.chapters

    val first = catalog.localBook(book, chapters)
    val second = catalog.localBook(book.copy(), chapters)
    assertSame(first, second, "unchanged record and chapter list must not rebuild the book")

    val rebuilt = catalog.localBook(book, chapters + OnlineChapter(id = "c9", title = "第9集", durationSeconds = 60))
    assertNotSame(first, rebuilt, "a changed chapter list must rebuild the book")
    assertEquals(chapters.size + 1, rebuilt.content.chapters.size)
  }

  @Test
  fun `refresh stores new chapters and keeps position and skip settings`() = runTest {
    // the persisted chapter list lives in its own file since the split
    chapterStore.put("A::$BOOK_ID", shelfBook().chapters)
    val store = FakeBooksStore(
      listOf(
        shelfBook().copy(
          currentChapterId = "c2",
          positionMs = 42_000L,
          skipIntroMs = 5_000L,
          skipOutroMs = 3_000L,
          chapters = emptyList(),
        ),
      ),
    )
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.refreshChapters(SOURCE, BOOK_ID) } returns shelfBook().chapters +
      OnlineChapter(id = "c4", title = "第4集", durationSeconds = 1700)

    val result = catalog.refreshChapters(bookId())

    assertEquals(OnlineChapterRefreshResult.Updated(added = 1, total = 4), result)
    val stored = store.data.first().single()
    // the shelf record stays metadata only: the chapter list lives in its own file
    assertEquals(emptyList(), stored.chapters)
    assertEquals("c2", stored.currentChapterId)
    assertEquals(42_000L, stored.positionMs)
    assertEquals(5_000L, stored.skipIntroMs)
    assertEquals(3_000L, stored.skipOutroMs)
    assertEquals(4, chapterStore.chapters("A::$BOOK_ID").size)
  }

  @Test
  fun `refreshing a paged source keeps the current window and playback position`() = runTest {
    val window = (31..150).map { OnlineChapter(id = "c$it", title = "Chapter $it", order = it) }
    chapterStore.put("A::$BOOK_ID", window)
    val store = FakeBooksStore(
      listOf(
        shelfBook().copy(
          chapters = emptyList(),
          currentChapterId = "c140",
          positionMs = 42_000L,
        ),
      ),
    )
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    coEvery { service.refreshChapters(SOURCE, BOOK_ID) } returns shelfBook().chapters

    assertEquals(OnlineChapterRefreshResult.UpToDate(120), catalog.refreshChapters(bookId()))
    assertEquals(window, chapterStore.chapters("A::$BOOK_ID"))
    assertEquals("c140", store.data.first().single().currentChapterId)
    assertEquals(42_000L, store.data.first().single().positionMs)
  }

  @Test
  fun `replace refresh swaps a paged window and resets a vanished position`() = runTest {
    val oldWindow = (1..100).map { OnlineChapter(id = "c$it", title = "Old $it", order = it) }
    chapterStore.put("A::$BOOK_ID", oldWindow)
    val fresh = listOf(
      OnlineChapter(id = "n1", title = "New 1", order = 1),
      OnlineChapter(id = "n2", title = "New 2", order = 2),
    )
    val store = FakeBooksStore(
      listOf(
        shelfBook().copy(
          chapters = emptyList(),
          currentChapterId = "c50",
          positionMs = 42_000L,
          skipIntroMs = 5_000L,
        ),
      ),
    )
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    coEvery { service.reloadPagedChapterWindow(SOURCE, BOOK_ID) } returns fresh

    val result = catalog.refreshChapters(bookId(), OnlineChapterRefreshMode.Replace)

    assertEquals(OnlineChapterRefreshResult.Replaced(total = 2), result)
    assertEquals(fresh, chapterStore.chapters("A::$BOOK_ID"))
    val stored = store.data.first().single()
    assertEquals("", stored.currentChapterId)
    assertEquals(0L, stored.positionMs)
    assertEquals(5_000L, stored.skipIntroMs)
  }

  @Test
  fun `replace refresh keeps a still-present position and reports unchanged lists up to date`() = runTest {
    val old = listOf(
      OnlineChapter(id = "c1", title = "Old 1", order = 1),
      OnlineChapter(id = "c2", title = "Old 2", order = 2),
    )
    chapterStore.put("A::$BOOK_ID", old)
    val fresh = listOf(
      OnlineChapter(id = "c1", title = "New 1", order = 1),
      OnlineChapter(id = "c2", title = "Old 2", order = 2),
    )
    val store = FakeBooksStore(
      listOf(shelfBook().copy(chapters = emptyList(), currentChapterId = "c2", positionMs = 42_000L)),
    )
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    coEvery { service.reloadPagedChapterWindow(SOURCE, BOOK_ID) } returns fresh

    val replaced = catalog.refreshChapters(bookId(), OnlineChapterRefreshMode.Replace)
    assertEquals(OnlineChapterRefreshResult.Replaced(total = 2), replaced)
    assertEquals(fresh, chapterStore.chapters("A::$BOOK_ID"))
    assertEquals("c2", store.data.first().single().currentChapterId)
    assertEquals(42_000L, store.data.first().single().positionMs)

    val upToDate = catalog.refreshChapters(bookId(), OnlineChapterRefreshMode.Replace)
    assertEquals(OnlineChapterRefreshResult.UpToDate(total = 2), upToDate)
  }

  @Test
  fun `failed replace refresh keeps the stored paged window`() = runTest {
    val window = (1..5).map { OnlineChapter(id = "c$it", title = "Old $it", order = it) }
    chapterStore.put("A::$BOOK_ID", window)
    val store = FakeBooksStore(listOf(shelfBook().copy(chapters = emptyList(), currentChapterId = "c3")))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.supportsChapterPaging(SOURCE) } returns true
    coEvery { service.reloadPagedChapterWindow(SOURCE, BOOK_ID) } throws OnlineSourceException("boom")

    val result = catalog.refreshChapters(bookId(), OnlineChapterRefreshMode.Replace)

    assertTrue(result is OnlineChapterRefreshResult.Failed)
    assertEquals(window, chapterStore.chapters("A::$BOOK_ID"))
    assertEquals("c3", store.data.first().single().currentChapterId)
  }

  @Test
  fun `refresh prefers measured durations over empty fresh ones`() = runTest {
    chapterStore.put("A::$BOOK_ID", shelfBook().chapters)
    val store = FakeBooksStore(listOf(shelfBook().copy(chapters = emptyList())))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    // the stream measured c3 while the source still reports nothing
    catalog.recordMeasuredDuration(SOURCE, BOOK_ID, "c3", 120_000L)
    coEvery { service.refreshChapters(SOURCE, BOOK_ID) } returns shelfBook().chapters

    val result = catalog.refreshChapters(bookId())

    assertEquals(OnlineChapterRefreshResult.UpToDate(total = 3), result)
    assertEquals(120, chapterStore.chapters("A::$BOOK_ID").single { it.id == "c3" }.durationSeconds)
  }

  @Test
  fun `a failed refresh keeps the stored chapters`() = runTest {
    chapterStore.put("A::$BOOK_ID", shelfBook().chapters)
    val store = FakeBooksStore(listOf(shelfBook().copy(chapters = emptyList())))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns store.data.first().single()
    coEvery { service.refreshChapters(SOURCE, BOOK_ID) } throws OnlineSourceException("boom")

    val result = catalog.refreshChapters(bookId())

    assertTrue(result is OnlineChapterRefreshResult.Failed)
    assertEquals(3, chapterStore.chapters("A::$BOOK_ID").size)
  }

  @Test
  fun `per book settings persist and surface in the synthesized book`() = runTest {
    val store = FakeBooksStore(listOf(shelfBook()))
    val catalog = OnlinePlaybackCatalog(service, store, chapterStore)

    catalog.setSkipIntro(bookId(), 5_000L)
    catalog.setSkipOutro(bookId(), 7_000L)
    catalog.setSkipSilence(bookId(), true)
    catalog.setPlaybackSpeed(bookId(), 1.5f)
    catalog.setGain(bookId(), 3.5f)

    val stored = store.data.first().single()
    assertEquals(5_000L, stored.skipIntroMs)
    assertEquals(7_000L, stored.skipOutroMs)
    assertTrue(stored.skipSilence)
    assertEquals(1.5f, stored.playbackSpeed)
    assertEquals(3.5f, stored.gain)
    coEvery { service.shelfBook("A::$BOOK_ID") } returns stored
    val book = assertNotNull(catalog.book(bookId()))
    assertEquals(5_000L, book.content.skipIntro)
    assertEquals(7_000L, book.content.skipOutro)
    assertTrue(book.content.skipSilence)
    assertEquals(1.5f, book.content.playbackSpeed)
    assertEquals(3.5f, book.content.gain)
  }

  /**
   * Waits for the real IO [OnlinePlaybackCatalog] persistenceScope to land
   * [chapterId]. Must use wall-clock time: runTest's withTimeout/delay are
   * virtual and never let the real IO dispatcher finish.
   */
  private suspend fun awaitStoreChapter(
    store: FakeBooksStore,
    chapterId: String,
  ) = withContext(Dispatchers.IO) {
    val mark = TimeSource.Monotonic.markNow()
    while (store.data.first().firstOrNull()?.currentChapterId != chapterId) {
      check(mark.elapsedNow() < 5_000.milliseconds) {
        "the position was never persisted to $chapterId"
      }
      Thread.sleep(10)
    }
  }

  private companion object {
    const val SOURCE = "A"
    const val BOOK_ID = "42"
    const val THIRD_PARTY_SOURCE = "A"
    const val STREAM_URL = "https://cdn.example.com/c1.mp3"
  }
}

/** In-memory books store; updateData runs the transform synchronously. */
private class FakeBooksStore(initial: List<OnlineBook> = emptyList()) : DataStore<List<OnlineBook>> {
  private val state = MutableStateFlow(initial)

  override val data: Flow<List<OnlineBook>> = state

  override suspend fun updateData(transform: suspend (List<OnlineBook>) -> List<OnlineBook>): List<OnlineBook> {
    val next = transform(state.value)
    state.value = next
    return next
  }
}

class OnlineStreamDurationProbeTest {

  @Test
  fun `ignores a false frame sync inside binary junk before the real audio`() {
    // 有声书章节常带内嵌封面：id3v2 之后的二进制区域里可能出现看似合法的
    // mpeg 帧头（此处声称 16kbps），真实音频是 24kbps 且成链。旧实现接受
    // 第一个"像样"的帧头，把 10 分钟的章节算成 15 分钟。
    val id3 = ByteArray(34).also { bytes ->
      "ID3".forEachIndexed { i, c -> bytes[i] = c.code.toByte() }
      bytes[9] = 24 // tag body 24 bytes
    }
    val falseSync = byteArrayOf(
      0xFF.toByte(),
      0xF2.toByte(),
      0x20,
      0xC0.toByte(), // mpeg2 l3 16kbps 22050Hz mono
    )
    val junk = ByteArray(46) // 无帧同步的二进制填充
    val realFrame = ByteArray(78).also { bytes ->
      // mpeg2 l3 24kbps, 78 bytes/frame
      bytes[0] = 0xFF.toByte()
      bytes[1] = 0xF2.toByte()
      bytes[2] = 0x30
      bytes[3] = 0xC0.toByte()
      for (i in 4 until bytes.size) bytes[i] = 0x55
    }
    val frames = 400
    val audio = ByteArray(78 * frames)
    for (i in audio.indices) audio[i] = realFrame[i % 78]
    val contentLength = (id3.size + falseSync.size + junk.size).toLong() + audio.size + 128
    val head = id3 + falseSync + junk + audio

    val estimated = OnlineStreamDurationProbe.estimateDurationMs(contentLength, head)

    val audioBytes = contentLength - id3.size - 128
    val expected = audioBytes * 8 / 24 // 真实的 24kbps 音频
    assertEquals(expected, estimated)
    assertTrue(estimated != audioBytes * 8 / 16) // 假同步的值必须落选
  }

  @Test
  fun `estimates cbr duration from size and bitrate`() {
    // mpeg1 layer III, 128 kbps, 44100 Hz: FF FB 90 00. The 128 byte id3v1
    // trailer is excluded from the audio bytes.
    val plain = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00, 0, 0, 0, 0)
    assertEquals(62_492L, OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, plain))
  }

  @Test
  fun `uses xing frame count when present`() {
    val head = mutableListOf<Byte>()
    head += listOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)
    head += "Xing".map { it.code.toByte() }
    head += listOf(0x00, 0x00, 0x00, 0x03) // flags: frames + bytes
    head += listOf(0x00, 0x00, 0x03, 0xE8.toByte()) // 1000 frames
    head += listOf(0, 0, 0, 0)
    val duration = OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, head.toByteArray())
    // 1000 frames * 1152 samples * 1000 / 44100 Hz
    assertEquals(26_122L, duration)
  }

  @Test
  fun `returns null for garbage`() {
    val head = ByteArray(64) { it.toByte() }
    head[0] = 0x12
    assertNull(OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, head))
  }

  @Test
  fun `uses vbri frame count when present`() {
    // mpeg1 stereo frame, then a VBRI tag at frame + 36 with 1000 frames at +14
    val head = ByteArray(64)
    head[0] = 0xFF.toByte()
    head[1] = 0xFB.toByte()
    head[2] = 0x90.toByte()
    "VBRI".forEachIndexed { i, c -> head[36 + i] = c.code.toByte() }
    head[50] = 0x00
    head[51] = 0x00
    head[52] = 0x03.toByte()
    head[53] = 0xE8.toByte()
    // 1000 frames * 1152 samples * 1000 / 44100 Hz
    assertEquals(26_122L, OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, head))
  }

  @Test
  fun `exact xing offset wins over a misplaced tag`() {
    // mpeg1 stereo frame: the real Xing header lives at frame + 36. A tag
    // without a frame count earlier in the window must not shadow it.
    val head = ByteArray(64)
    head[0] = 0xFF.toByte()
    head[1] = 0xFB.toByte()
    head[2] = 0x90.toByte()
    "Xing".forEachIndexed { i, c -> head[10 + i] = c.code.toByte() }
    "Xing".forEachIndexed { i, c -> head[36 + i] = c.code.toByte() }
    head[40] = 0x00
    head[41] = 0x00
    head[42] = 0x00
    head[43] = 0x03
    head[44] = 0x00
    head[45] = 0x00
    head[46] = 0x03.toByte()
    head[47] = 0xE8.toByte()
    assertEquals(26_122L, OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, head))
  }

  @Test
  fun `cbr estimate excludes the id3v2 tag`() {
    // id3v2 with a 100 byte body, then a 128 kbps mpeg1 frame
    val head = ByteArray(110 + 8)
    head[0] = 'I'.code.toByte()
    head[1] = 'D'.code.toByte()
    head[2] = '3'.code.toByte()
    head[9] = 100.toByte()
    head[110] = 0xFF.toByte()
    head[111] = 0xFB.toByte()
    head[112] = 0x90.toByte()
    // (1_000_000 - 110 - 128) * 8 / 128
    assertEquals(62_485L, OnlineStreamDurationProbe.estimateDurationMs(1_000_000L, head))
  }
}
