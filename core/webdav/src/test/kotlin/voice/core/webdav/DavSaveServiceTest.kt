package voice.core.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import voice.core.webdav.DavSaveException.Reason
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class DavSaveServiceTest {
  @get:Rule val files = TemporaryFolder()
  private val server = MockWebServer()
  private lateinit var store: MemoryDataStore<List<WebDavServer>>
  private lateinit var service: DavSaveService

  @Before
  fun setUp() {
    server.start()
    store = MemoryDataStore(listOf(WebDavServer("id", "NAS", server.url("/dav").toString(), "user", "pw")))
    service = DavSaveService(store, testWebDavSecrets(), WebDavClient())
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun listsOnlyDirectDirectoriesAndChecksCurrentDirectory() = runTest {
    val root = service.servers().single()
    assertEquals("NAS", root.label)
    assertEquals(0, server.requestCount)
    server.enqueue(regressionDavListing("/dav/", "/dav/music/", "/dav/music/nested/", "/dav/song.mp3", "/other/"))
    val music = service.children(root).single()
    assertEquals(server.url("/dav/music/").toString(), music.url)
    assertEquals("music", music.label)
    server.enqueue(regressionDavListing("/dav/music/"))
    service.check(music)
    assertEquals("1", take().headers["Depth"])
    assertEquals("0", take().headers["Depth"])
    enqueue(401)
    assertEquals(Reason.AUTH, assertFailsWith<DavSaveException> { service.check(music) }.reason)
    enqueue(404)
    assertEquals(Reason.MISSING, assertFailsWith<DavSaveException> { service.check(music) }.reason)
  }

  @Test
  fun rejectsChangesAndEscapingPathsBeforeNetworkAccess() = runTest {
    val root = service.servers().single()
    val file = files.newFile()
    for (url in listOf("https://example.org/dav/", server.url("/dav-other/").toString(), root.url + "%252e%252e/")) {
      assertEquals(Reason.CHANGED, assertFailsWith<DavSaveException> { service.check(root.copy(url = url)) }.reason)
    }
    val invalid = assertFailsWith<DavSaveException> { service.write(root, "a%2Fb", file, "audio/mpeg") }
    assertEquals(Reason.UNSUPPORTED, invalid.reason)
    val _ = store.updateData { listOf(it.single().copy(username = "another")) }
    assertEquals(Reason.CHANGED, assertFailsWith<DavSaveException> { service.check(root) }.reason)
    assertEquals(0, server.requestCount)
  }

  @Test
  fun checksUnnamedServerRootAndRefusesRedirects() = runTest {
    val _ = store.updateData { listOf(it.single().copy(baseUrl = server.url("/").toString())) }
    val root = service.servers().single()
    server.enqueue(regressionDavListing("/"))
    service.check(root)
    server.enqueue(MockResponse.Builder().code(302).setHeader("Location", "/elsewhere/").build())
    assertEquals(Reason.UNSUPPORTED, assertFailsWith<DavSaveException> { service.check(root) }.reason)
    assertEquals(2, server.requestCount)
  }

  @Test
  fun streamsToTemporaryFileAndCommitsWithoutReplacing() = runTest {
    val root = service.servers().single()
    val file = files.newFile().apply { writeText("song") }
    enqueue(201)
    enqueue(201)
    service.write(root, "a b.mp3", file, "audio/mpeg")
    val put = take()
    assertEquals("PUT", put.method)
    assertEquals("*", put.headers["If-None-Match"])
    assertEquals("song", put.body?.utf8())
    assertTrue(put.url.encodedPath.startsWith("/dav/.timbre-"))
    val move = take()
    assertEquals("MOVE", move.method)
    assertEquals(put.url, move.url)
    assertEquals("F", move.headers["Overwrite"])
    assertEquals(server.url("/dav/a%20b.mp3").toString(), move.headers["Destination"])
  }

  @Test
  fun rejectedPutDistinguishesWriteDenialFromAuthentication() = runTest {
    val root = service.servers().single()
    val file = files.newFile()
    for ((code, reason) in listOf(403 to Reason.WRITE_DENIED, 401 to Reason.AUTH)) {
      enqueue(code)
      val failure = assertFailsWith<DavSaveException> { service.write(root, "a.mp3", file, "audio/mpeg") }
      assertEquals(reason, failure.reason)
      assertEquals("PUT", take().method)
    }
    assertEquals(2, server.requestCount)
  }

  @Test
  fun changedAccountDuringPutPreventsMoveAndCleansStagingFile() = runTest {
    val root = service.servers().single()
    val file = files.newFile().apply { writeText("song") }
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        if (request.method == "PUT") {
          val _ = runBlocking { store.updateData { listOf(it.single().copy(username = "another")) } }
          return MockResponse.Builder().code(201).build()
        }
        return MockResponse.Builder().code(204).build()
      }
    }
    val failure = assertFailsWith<DavSaveException> { service.write(root, "a.mp3", file, "audio/mpeg") }
    assertEquals(Reason.CHANGED, failure.reason)
    val put = take()
    assertEquals("PUT", put.method)
    val cleanup = take()
    assertEquals("DELETE", cleanup.method)
    assertEquals(put.url, cleanup.url)
    assertEquals(2, server.requestCount)
  }

  @Test
  fun failedMoveCleansOnlyStagingFile() = runTest {
    val root = service.servers().single()
    val file = files.newFile()
    val failures = listOf(405 to Reason.UNSUPPORTED, 403 to Reason.WRITE_DENIED, 401 to Reason.AUTH)
    for ((code, reason) in failures) {
      enqueue(201)
      enqueue(code)
      enqueue(204)
      val failure = assertFailsWith<DavSaveException> { service.write(root, "a.mp3", file, "audio/mpeg") }
      assertEquals(reason, failure.reason)
      val put = take()
      assertEquals("MOVE", take().method)
      val cleanup = take()
      assertEquals("DELETE", cleanup.method)
      assertEquals(put.url, cleanup.url)
    }
    assertEquals(3 * failures.size, server.requestCount)
  }

  @Test
  fun onlyConfirmedTargetIsAConflict() = runTest {
    val root = service.servers().single()
    val file = files.newFile()
    suspend fun failure() = assertFailsWith<DavSaveException> { service.write(root, "a.mp3", file, "audio/mpeg") }.reason
    enqueue(412)
    assertEquals(Reason.UNSUPPORTED, failure())
    assertEquals("PUT", take().method)
    for (exists in listOf(true, false)) {
      enqueue(201)
      enqueue(412)
      enqueue(204)
      if (exists) server.enqueue(regressionDavListing("/dav/a.mp3")) else enqueue(404)
      assertEquals(if (exists) Reason.CONFLICT else Reason.UNSUPPORTED, failure())
      val put = take()
      assertEquals("MOVE", take().method)
      assertEquals(put.url, take().url)
      val check = take()
      assertEquals("PROPFIND", check.method)
      assertEquals("0", check.headers["Depth"])
      assertEquals("/dav/a.mp3", check.url.encodedPath)
    }
  }

  private fun enqueue(code: Int) = server.enqueue(MockResponse.Builder().code(code).build())

  private fun take() = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
}
