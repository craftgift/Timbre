package voice.core.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.ChapterRepo
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavTrackExporterTest {
  @get:Rule val temp = TemporaryFolder()
  private val server = MockWebServer()
  private val books = mockk<BookContentRepo>()
  private val chapters = mockk<ChapterRepo>()
  private val client = WebDavClient()
  private lateinit var exporter: WebDavTrackExporter
  private lateinit var store: MemoryDataStore<List<WebDavServer>>
  private lateinit var book: BookId
  private lateinit var song: ChapterId
  private var length = 4096L
  private val mp3 = "ID3".encodeToByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, 4, 0, 0, 0, 0, -1, -5, -112, 0)

  @Before fun setup() {
    server.start()
    store =
      MemoryDataStore(listOf(WebDavServer("source", "Music", server.url("/dav").toString(), "source", testWebDavSecrets().encrypt("pw"))))
    book = BookId(server.url("/dav/music").toString())
    song = ChapterId("${book.value}/A+B.mp3")
    val content = mockk<BookContent> {
      every { isActive } returns true
      every { chapters } returns listOf(song)
    }
    coEvery { books.get(any()) } returns content
    coEvery { chapters.get(song) } answers { Chapter(song, null, 0L, Instant.EPOCH, length, emptyList()) }
    exporter = WebDavTrackExporter(books, chapters, store, testWebDavSecrets(), client)
  }

  @After fun close() = server.close()

  private suspend fun capture() = checkNotNull(exporter.capture(book, song))
  private fun response(data: ByteArray) = MockResponse.Builder().body(Buffer().write(data)).build()

  @Test fun streamsTaggedAudioWithoutChangingItAndCollectsOnlyMatchingFiles() = runBlocking {
    length = 3L * 1024 * 1024
    val audio = mp3.copyOf(length.toInt())
    val lyrics = "[00:01.00]中文".encodeToByteArray().copyOf(4096)
    val cover = byteArrayOf(-1, -40, -1).copyOf(4096)
    server.enqueue(response(audio))
    server.enqueue(regressionDavListing("/dav/music/", "/dav/music/A+B.LRC", "/dav/music/A+B.jpg", "/dav/music/other.png"))
    server.enqueue(response(lyrics))
    server.enqueue(response(cover))
    val result = exporter.prepare(capture(), temp.root)
    assertEquals("A+B.mp3", result.audio.name)
    assertContentEquals(audio, result.audio.readBytes())
    assertFalse(result.partial)
    assertEquals(listOf("A+B.LRC", "A+B.jpg"), result.extras.map { it.name })
    assertContentEquals(lyrics, result.extras[0].readBytes())
    assertContentEquals(cover, result.extras[1].readBytes())
    assertEquals(4, server.requestCount)
    for (method in listOf("GET", "PROPFIND", "GET", "GET")) {
      val request = server.takeRequest()
      assertEquals(method, request.method)
      assertEquals(client.basicAuth("source", "pw"), request.headers["Authorization"])
    }
  }

  @Test fun missingAttachmentsAreNormalButFailuresArePartial() = runBlocking {
    for (missing in listOf(true, false)) {
      server.enqueue(response(mp3.copyOf(4096)))
      if (missing) {
        server.enqueue(regressionDavListing("/dav/music/"))
      } else {
        server.enqueue(regressionDavListing("/dav/music/A+B.lrc", "/dav/music/A+B.png"))
        server.enqueue(MockResponse.Builder().code(302).setHeader("Location", "/outside").build())
        server.enqueue(response("\u0089PNG\r\n\u001a\n".toByteArray(Charsets.ISO_8859_1).copyOf(4096)))
      }
      val result = exporter.prepare(capture(), temp.newFolder())
      assertEquals(!missing, result.partial)
      assertEquals(if (missing) emptyList() else listOf("A+B.png"), result.extras.map { it.name })
    }
    assertEquals(6, server.requestCount)
  }

  @Test fun rejectsRedirectPartialEmptyTruncatedAndFakeAudio() = runBlocking {
    val responses = listOf(
      MockResponse.Builder().code(302).setHeader("Location", "/other").build(),
      MockResponse.Builder().code(206).build(),
      response(byteArrayOf()),
      response(mp3.copyOf(400)),
      response("<html>".encodeToByteArray().copyOf(4096)),
      response(mp3.copyOf(4096).apply { this[14] = 0 }),
    )
    for (response in responses) {
      server.enqueue(response)
      val _ = assertFailsWith<DavSaveException> { exporter.prepare(capture(), temp.root) }
      assertTrue(temp.root.listFiles()!!.isEmpty())
    }
    assertEquals(responses.size, server.requestCount)
  }

  @Test fun checksMembershipUrlAccountAndSameDestinationBeforeNetwork() = runBlocking {
    val track = capture()
    assertEquals("A+B", track.title)
    val target = DavSaveFolder("source", "binding", "${book.value}/", "music")
    assertTrue(track.conflictsWith(target))
    assertFalse(track.conflictsWith(target.copy(serverId = "target")))
    assertFalse(track.conflictsWith(target.copy(url = target.url + "other/")))
    assertNull(exporter.capture(book, ChapterId("${book.value}/other.mp3")))
    assertNull(exporter.capture(BookId("${book.value}/other"), song))
    for (name in listOf("..%252fA.mp3", "A.mp3?x", "A.mp3#x", "A%5cB.mp3")) {
      assertNull(exporter.capture(book, ChapterId("${book.value}/$name")))
    }
    val _ = store.updateData { listOf(it.single().copy(username = "another")) }
    assertEquals(DavSaveException.Reason.CHANGED, assertFailsWith<DavSaveException> { exporter.prepare(track, temp.root) }.reason)
    val _ = store.updateData { emptyList() }
    assertNull(exporter.capture(book, song))
    assertEquals(0, server.requestCount)
  }

  @Test fun foreignSidecarNeverReceivesARequest() = runBlocking {
    server.enqueue(response(mp3.copyOf(4096)))
    server.enqueue(regressionDavListing("/dav/other/A+B.lrc", "https://other.example/dav/music/A+B.jpg"))
    val result = exporter.prepare(capture(), temp.root)
    assertTrue(result.partial)
    assertTrue(result.extras.isEmpty())
    assertEquals(2, server.requestCount)
  }

  @Test fun cancellationInterruptsStalledBodyAndRemovesStagingFile() = runBlocking {
    length = 1024 * 1024L
    server.enqueue(
      MockResponse.Builder().body(Buffer().write(mp3.copyOf(length.toInt())))
        .throttleBody(8192, 1, TimeUnit.SECONDS).build(),
    )
    val track = capture()
    val job = launch(Dispatchers.IO) { val _ = exporter.prepare(track, temp.root) }
    withTimeout(5000) { while (File(temp.root, "A+B.mp3").length() == 0L) delay(10) }
    withTimeout(2000) { job.cancelAndJoin() }
    assertTrue(temp.root.listFiles()!!.isEmpty())
    assertEquals(1, server.requestCount)
  }
}
