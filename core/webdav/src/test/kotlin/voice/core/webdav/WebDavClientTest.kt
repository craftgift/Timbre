package voice.core.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import voice.core.data.MAX_ID3_BYTES
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavClientTest {

  private lateinit var server: MockWebServer
  private val client = WebDavClient()

  @Before
  fun setUp() {
    server = MockWebServer()
    server.start()
  }

  @After
  fun tearDown() {
    server.close()
  }

  private fun newServer(trustAll: Boolean = false): WebDavServer {
    return WebDavServer(
      id = "1",
      name = "nas",
      baseUrl = server.url("/dav").toString().trimEnd('/'),
      username = "user",
      encryptedPassword = "",
      trustAllCertificates = trustAll,
    )
  }

  @Test
  fun trackHeaderReadsOnlyTheDeclaredTagWhenRangeIsIgnored() = runTest {
    val tag = "ID3\u0003\u0000\u0000\u0000\u0000\u0000\u0001x"
    server.enqueue(MockResponse.Builder().body(tag + "audio data").build())
    val bytes = client.readTrackHeader(newServer(), "secret", server.url("/dav/test.mp3").toString())
    assertEquals(tag, bytes?.decodeToString())
    assertEquals("bytes=0-${MAX_ID3_BYTES - 1}", server.takeRequest().headers["Range"])
  }

  @Test
  fun sidecarsMustBeRegularSiblingsOnTheSameServer() {
    val folder = server.url("/dav/music/")
    val url = server.url("/dav/music/song.lrc")
    val file = WebDavResource(url.toString(), "song.lrc", false, 1, 0)
    assertEquals(url, file.siblingUrl(folder))
    assertNull(file.copy(isDirectory = true).siblingUrl(folder))
    assertNull(file.copy(name = "other.lrc").siblingUrl(folder))
    assertNull(file.copy(url = server.url("/dav/other/song.lrc").toString()).siblingUrl(folder))
    assertNull(file.copy(url = "https://other.example/dav/music/song.lrc").siblingUrl(folder))
  }

  @Test
  fun listSendsPropfindWithBasicAuthAndDepth() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(207)
        .body(propfindBody())
        .build(),
    )
    val serverConfig = newServer()

    val resources = client.list(serverConfig, "secret", url = server.url("/dav").toString())

    assertEquals(expected = 2, actual = resources.size)
    val recorded = server.takeRequest()
    assertEquals(expected = "PROPFIND", actual = recorded.method)
    assertEquals(expected = "1", actual = recorded.headers["Depth"])
    assertEquals(
      expected = "Basic ${java.util.Base64.getEncoder().encodeToString("user:secret".toByteArray())}",
      actual = recorded.headers["Authorization"],
    )
  }

  @Test
  fun listCachesTheDirectory() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(207)
        .body(propfindBody())
        .build(),
    )
    val serverConfig = newServer()
    val url = server.url("/dav").toString()

    client.list(serverConfig, "secret", url).let { check(it.isNotEmpty()) }
    val second = client.list(serverConfig, "secret", url)
    check(second.size == 2)

    assertEquals(expected = 2, actual = second.size)
    assertEquals(expected = 1, actual = server.requestCount)
  }

  @Test
  fun delayedListingCannotOverwriteNewerRefresh() = withDelayedListing { config, release ->
    assertEquals("02.mp3", client.list(config, "secret", config.baseUrl, refresh = true).last().name)
    release()
  }

  @Test
  fun invalidationDiscardsInFlightListing() = withDelayedListing { config, release ->
    client.invalidateListingsForServer(config.id)
    release()
  }

  @Test
  fun cancelledListingAllowsFreshRetry() = withDelayedListing(cancel = true) { _, release -> release() }

  private fun withDelayedListing(
    cancel: Boolean = false,
    action: suspend (WebDavServer, suspend () -> Unit) -> Unit,
  ) = runBlocking {
    val config = newServer()
    val first = AtomicBoolean(true)
    val started = CountDownLatch(1)
    val resume = CountDownLatch(1)
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val name = if (first.getAndSet(false)) {
          started.countDown()
          check(resume.await(10, TimeUnit.SECONDS))
          "01.mp3"
        } else {
          "02.mp3"
        }
        return MockResponse.Builder().code(207).body(propfindBody().replace("01.mp3", name)).build()
      }
    }
    val old = async(Dispatchers.IO) { client.list(config, "secret", config.baseUrl) }
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS))
      action(config) {
        if (cancel) old.cancelAndJoin()
        resume.countDown()
        if (!cancel) assertEquals("01.mp3", old.await().last().name)
      }
      repeat(2) { assertEquals("02.mp3", client.list(config, "secret", config.baseUrl).last().name) }
      assertEquals(2, server.requestCount)
    } finally {
      resume.countDown()
    }
  }

  @Test
  fun totalCachedResourcesAreBoundedAcrossDirectories() = runTest {
    val body = largeListingBody(10_001)
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(207).body(body).build()
    }
    val config = newServer()
    val first = server.url("/dav/first/").toString()
    val second = server.url("/dav/second/").toString()

    assertEquals(10_001, client.list(config, "secret", first).size)
    assertEquals(10_001, client.list(config, "secret", second).size)
    assertEquals(10_001, client.list(config, "secret", second).size)
    assertEquals(2, server.requestCount)
    assertEquals(10_001, client.list(config, "secret", first).size)
    assertEquals(3, server.requestCount, "The older listing must be evicted even with only two cached directories")
  }

  @Test
  fun oversizedDirectoryIsReturnedWithoutCachingOrEvictingSmallListings() = runTest {
    val large = largeListingBody(20_001).replace("/dav/", "/dav/large/")
    val smallBody = propfindBody().replace("/dav/", "/dav/small/")
    server.enqueue(MockResponse.Builder().code(207).body(smallBody).build())
    repeat(2) { server.enqueue(MockResponse.Builder().code(207).body(large).build()) }
    server.enqueue(MockResponse.Builder().code(207).body(smallBody).build())
    val config = newServer()
    val small = server.url("/dav/small/").toString()
    val largeUrl = server.url("/dav/large/").toString()

    assertEquals(2, client.list(config, "secret", small).size)
    repeat(2) { assertEquals(20_001, client.list(config, "secret", largeUrl).size) }
    assertEquals(2, client.list(config, "secret", small).size)
    assertEquals(3, server.requestCount)
  }

  private fun largeListingBody(count: Int): String = buildString {
    append("<d:multistatus xmlns:d=\"DAV:\">")
    repeat(count) { index ->
      append(
        "<d:response><d:href>/dav/audio$index.mp3</d:href><d:propstat><d:prop><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>",
      )
    }
    append("</d:multistatus>")
  }

  @Test
  fun listingsAreScopedPerServer() = runTest {
    repeat(2) {
      server.enqueue(
        MockResponse.Builder()
          .code(207)
          .body(propfindBody())
          .build(),
      )
    }
    val url = server.url("/dav").toString()

    client.list(newServer().copy(id = "one"), "secret", url).let { check(it.isNotEmpty()) }
    client.list(newServer().copy(id = "two"), "secret", url).let { check(it.isNotEmpty()) }

    // the same url on another server (e.g. after re-adding a nas) must not
    // be served from the other server's listing
    assertEquals(expected = 2, actual = server.requestCount)
  }

  @Test
  fun listInvalidationForcesARefetch() = runTest {
    repeat(2) {
      server.enqueue(
        MockResponse.Builder()
          .code(207)
          .body(propfindBody())
          .build(),
      )
    }
    val serverConfig = newServer()
    val url = server.url("/dav").toString()

    client.list(serverConfig, "secret", url).let { check(it.isNotEmpty()) }
    client.invalidateListingsForServer(serverConfig)
    client.list(serverConfig, "secret", url).let { check(it.isNotEmpty()) }

    assertEquals(expected = 2, actual = server.requestCount)
  }

  @Test
  fun refreshBypassesTheCachedDirectoryListing() = runTest {
    val firstBody = propfindBody()
    val secondBody = firstBody.replace("01.mp3", "02.mp3")
    server.enqueue(MockResponse.Builder().code(207).body(firstBody).build())
    server.enqueue(MockResponse.Builder().code(207).body(secondBody).build())
    val serverConfig = newServer()
    val url = server.url("/dav").toString()

    assertEquals("01.mp3", client.list(serverConfig, "secret", url).last().name)
    assertEquals("02.mp3", client.list(serverConfig, "secret", url, refresh = true).last().name)
    assertEquals(2, server.requestCount)
  }

  @Test
  fun learnedDigestDoesNotLeakIntoAnotherServerOnTheSameOrigin() = runTest {
    // A connection test builds a synthetic record; two different servers sharing an
    // origin must still learn their authentication scheme independently.
    server.enqueue(
      MockResponse.Builder()
        .code(401)
        .addHeader("WWW-Authenticate", "Digest realm=\"dav\", nonce=\"abc\", qop=\"auth\"")
        .build(),
    )
    server.enqueue(
      MockResponse.Builder()
        .code(207)
        .body(propfindBody())
        .build(),
    )
    val digestServer = newServer().copy(id = "probe")

    client.list(digestServer, "secret", server.url("/dav").toString()).let { check(it.isNotEmpty()) }
    assertEquals(expected = null, client.preemptiveAuthHeader(digestServer, "secret"))

    // A different id on a different origin keeps its pre-emptive Basic header.
    val otherServer = digestServer.copy(id = "other", baseUrl = "https://elsewhere.example/dav")
    assertEquals(
      expected = "Basic ${java.util.Base64.getEncoder().encodeToString("user:secret".toByteArray())}",
      actual = client.preemptiveAuthHeader(otherServer, "secret"),
    )
  }

  @Test
  fun oversizedMultistatusBodyIsRejectedInsteadOfBuffered() = runTest {
    // The listing is read fully into memory, so a huge or hostile body has to be refused.
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val filler = "x".repeat(9 * 1024 * 1024)
        return MockResponse.Builder()
          .code(207)
          .body("<multistatus xmlns=\"DAV:\"><response><href>/dav/$filler</href></response></multistatus>")
          .build()
      }
    }
    val serverConfig = newServer()

    val failure = assertFailsWith<IOException> {
      client.list(serverConfig, "secret", server.url("/dav/").toString())
    }
    assertTrue(failure.message.orEmpty().contains("exceeds the size limit"), "unexpected message: ${failure.message}")
  }

  @Test
  fun listingCacheIsBounded() = runTest {
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        return MockResponse.Builder()
          .code(207)
          .body(propfindBody())
          .build()
      }
    }
    val serverConfig = newServer()
    val total = 300
    repeat(total) { index ->
      client.list(serverConfig, "secret", server.url("/dav/dir$index/").toString())
        .let { check(it.isNotEmpty()) }
    }
    val afterFirstPass = server.requestCount

    // with an unbounded cache this second pass would be fully served from
    // memory; a bounded cache must have evicted and refetch instead
    repeat(total) { index ->
      client.list(serverConfig, "secret", server.url("/dav/dir$index/").toString())
        .let { check(it.isNotEmpty()) }
    }

    assertTrue(server.requestCount > afterFirstPass)
  }

  @Test
  fun listRetriesWithATrailingSlash() = runTest {
    // servers that only answer a PROPFIND in the trailing slash form of a
    // collection hand out something that is no multistatus for the slash-less
    // form (the http client follows their redirect as a GET)
    server.enqueue(
      MockResponse.Builder()
        .code(200)
        .body("<html>directory listing</html>")
        .build(),
    )
    server.enqueue(
      MockResponse.Builder()
        .code(207)
        .body(propfindBody())
        .build(),
    )

    val resources = client.list(newServer(), "secret", url = server.url("/dav").toString())

    assertEquals(expected = 2, actual = resources.size)
    assertEquals(expected = 2, actual = server.requestCount)
  }

  @Test
  fun propfindUnauthorizedThrowsAuthException() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(401)
        .build(),
    )

    kotlin.test.assertFailsWith<WebDavException.Auth> {
      client.list(newServer(), "wrong", url = server.url("/dav").toString())
    }
  }

  @Test
  fun digestChallengeIsRetriedWithDigestAuthorization() = runTest {
    val nonce = "fixed-nonce"
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val authorization = request.headers["Authorization"].orEmpty()
        return if (authorization.startsWith("Digest ")) {
          MockResponse.Builder()
            .code(207)
            .body(propfindBody())
            .build()
        } else {
          MockResponse.Builder()
            .code(401)
            .setHeader(
              "WWW-Authenticate",
              "Digest realm=\"dav\", nonce=\"$nonce\", qop=\"auth\", algorithm=MD5",
            )
            .build()
        }
      }
    }

    val resources = client.list(newServer(), "secret", url = server.url("/dav").toString())

    assertEquals(expected = 2, actual = server.requestCount)
    assertEquals(expected = 2, actual = resources.size)
    val requests = listOf(server.takeRequest(), server.takeRequest())
    val digestHeader = requests.asSequence()
      .mapNotNull { it.headers["Authorization"] }
      .firstOrNull { it.startsWith("Digest ") }
    assertTrue(digestHeader != null)
    assertTrue(digestHeader.contains("username=\"user\""))
    assertTrue(digestHeader.contains("nonce=\"$nonce\""))
  }

  @Test
  fun digestServersSkipPreemptiveBasicAfterLearning() = runTest {
    val nonce = "fixed-nonce"
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val authorization = request.headers["Authorization"].orEmpty()
        return if (authorization.startsWith("Digest ")) {
          MockResponse.Builder()
            .code(207)
            .body(propfindBody())
            .build()
        } else {
          // this server only speaks Digest: even a correct Basic is rejected
          MockResponse.Builder()
            .code(401)
            .setHeader(
              "WWW-Authenticate",
              "Digest realm=\"dav\", nonce=\"$nonce\", qop=\"auth\", algorithm=MD5",
            )
            .build()
        }
      }
    }
    val serverConfig = newServer()

    client.list(serverConfig, "secret", server.url("/dav/a/").toString()).let { check(it.isNotEmpty()) }
    client.list(serverConfig, "secret", server.url("/dav/b/").toString()).let { check(it.isNotEmpty()) }

    // first contact costs pre-emptive Basic + Digest retry; once learned the
    // client sends a bare request straight into the Digest handshake
    assertEquals(expected = 4, actual = server.requestCount)
    val authorizations = List(4) { server.takeRequest().headers["Authorization"].orEmpty() }
    assertTrue(authorizations[0].startsWith("Basic "))
    assertTrue(authorizations[1].startsWith("Digest "))
    assertEquals(expected = "", actual = authorizations[2])
    assertTrue(authorizations[3].startsWith("Digest "))
  }

  @Test
  fun `fresh backup listing does not send Basic after learning Digest`() = runTest {
    val nonce = "fixed-nonce"
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val authorization = request.headers["Authorization"].orEmpty()
        return if (authorization.startsWith("Digest ")) {
          MockResponse.Builder()
            .code(207)
            .body(propfindBody())
            .build()
        } else {
          MockResponse.Builder()
            .code(401)
            .setHeader(
              "WWW-Authenticate",
              "Digest realm=\"dav\", nonce=\"$nonce\", qop=\"auth\", algorithm=MD5",
            )
            .build()
        }
      }
    }
    val serverConfig = newServer()

    client.list(serverConfig, "secret", server.url("/dav/initial/").toString()).let { check(it.isNotEmpty()) }
    client.listBackupResources(serverConfig, "secret", server.url("/dav/backups/").toString()).let { check(it.isNotEmpty()) }

    assertEquals(expected = 4, actual = server.requestCount)
    val authorizations = List(4) { server.takeRequest().headers["Authorization"].orEmpty() }
    assertTrue(authorizations[0].startsWith("Basic "))
    assertTrue(authorizations[1].startsWith("Digest "))
    assertEquals(expected = "", actual = authorizations[2])
    assertTrue(authorizations[3].startsWith("Digest "))
  }

  @Test
  fun basicServersKeepPreemptiveBasic() = runTest {
    val expectedAuth =
      "Basic ${java.util.Base64.getEncoder().encodeToString("user:secret".toByteArray())}"
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        return if (request.headers["Authorization"] == expectedAuth) {
          MockResponse.Builder()
            .code(207)
            .body(propfindBody())
            .build()
        } else {
          MockResponse.Builder()
            .code(401)
            .build()
        }
      }
    }
    val serverConfig = newServer()

    // a plain 401 without a Digest challenge must not teach Digest-only mode
    client.list(serverConfig, "secret", server.url("/dav/a/").toString()).let { check(it.isNotEmpty()) }
    client.list(serverConfig, "secret", server.url("/dav/b/").toString()).let { check(it.isNotEmpty()) }

    assertEquals(expected = 2, actual = server.requestCount)
  }

  @Test
  fun probeReportsSupportedRange() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(207)
        .body(propfindBody())
        .build(),
    )
    server.enqueue(
      MockResponse.Builder()
        .code(206)
        .body("x")
        .build(),
    )

    val result = client.probe(newServer(), "secret", url = server.url("/dav").toString())

    assertTrue(result is WebDavProbeResult.Success && result.rangeSupported)
    val propfindRequest = server.takeRequest()
    assertEquals(expected = "PROPFIND", actual = propfindRequest.method)
    val rangeRequest = server.takeRequest()
    assertEquals(expected = "bytes=0-0", actual = rangeRequest.headers["Range"])
  }

  @Test
  fun probeReportsAuthErrors() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(401)
        .build(),
    )

    val result = client.probe(newServer(), "wrong", url = server.url("/dav").toString())

    assertEquals(expected = WebDavProbeResult.AuthError, actual = result)
  }

  @Test
  fun putSendsTheBodyWithBasicAuth() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(201)
        .build(),
    )
    val body = """{"version":1}""".toByteArray()
    val url = server.url("/dav/.timbre-backup.json").toString()

    client.put(newServer(), "secret", url, body, contentType = "application/json")

    val recorded = server.takeRequest()
    assertEquals(expected = "PUT", actual = recorded.method)
    assertEquals(expected = "application/json", actual = recorded.headers["Content-Type"])
    assertEquals(expected = """{"version":1}""", actual = recorded.body?.utf8())
    assertEquals(
      expected = "Basic ${java.util.Base64.getEncoder().encodeToString("user:secret".toByteArray())}",
      actual = recorded.headers["Authorization"],
    )
  }

  @Test
  fun putMapsAuthAndHttpFailures() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(401)
        .build(),
    )
    assertFailsWith<WebDavException.Auth> {
      client.put(newServer(), "wrong", server.url("/dav/x").toString(), ByteArray(0), "application/json")
    }

    server.enqueue(
      MockResponse.Builder()
        .code(507)
        .build(),
    )
    val http = assertFailsWith<WebDavException.Http> {
      client.put(newServer(), "secret", server.url("/dav/x").toString(), ByteArray(0), "application/json")
    }
    assertEquals(expected = 507, actual = http.code)

    server.enqueue(
      MockResponse.Builder()
        .code(403)
        .build(),
    )
    assertFailsWith<WebDavException.Forbidden> {
      client.put(newServer(), "secret", server.url("/dav/x").toString(), ByteArray(0), "application/json")
    }
  }

  @Test
  fun getBytesReturnsTheBodyOrNullWhenMissing() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(200)
        .body("""{"version":1}""")
        .build(),
    )
    val url = server.url("/dav/.timbre-backup.json").toString()

    val bytes = client.getBytes(newServer(), "secret", url)
    assertEquals(expected = """{"version":1}""", actual = bytes?.decodeToString())
    assertEquals(expected = "GET", actual = server.takeRequest().method)

    server.enqueue(
      MockResponse.Builder()
        .code(404)
        .build(),
    )
    assertNull(client.getBytes(newServer(), "secret", url))
  }

  @Test
  fun getBytesMapsAuthFailures() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(401)
        .build(),
    )

    assertFailsWith<WebDavException.Auth> {
      client.getBytes(newServer(), "wrong", server.url("/dav/x").toString())
    }
  }

  @Test
  fun getBytesMapsForbiddenSeparately() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(403)
        .build(),
    )

    assertFailsWith<WebDavException.Forbidden> {
      client.getBytes(newServer(), "secret", server.url("/dav/x").toString())
    }
  }

  @Test
  fun probeReportsForbiddenSeparately() = runTest {
    server.enqueue(
      MockResponse.Builder()
        .code(403)
        .build(),
    )

    val result = client.probe(newServer(), "secret", url = server.url("/dav").toString())

    assertEquals(expected = WebDavProbeResult.Forbidden, actual = result)
  }

  private fun propfindBody(): String {
    return """
      <?xml version="1.0"?>
      <d:multistatus xmlns:d="DAV:">
        <d:response>
          <d:href>/dav/</d:href>
          <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
        </d:response>
        <d:response>
          <d:href>/dav/book/</d:href>
          <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat>
        </d:response>
        <d:response>
          <d:href>/dav/01.mp3</d:href>
          <d:propstat><d:prop>
            <d:getcontentlength>42</d:getcontentlength>
          </d:prop></d:propstat>
        </d:response>
      </d:multistatus>
    """.trimIndent()
  }
}
