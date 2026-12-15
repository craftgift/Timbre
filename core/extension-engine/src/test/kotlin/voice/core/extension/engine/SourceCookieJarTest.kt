package voice.core.extension.engine

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A cookie jar must be strictly additive: a source created without one has to
 * see exactly the traffic it saw before login support existed.
 */
class SourceCookieJarTest {
  private lateinit var server: MockWebServer
  private lateinit var client: OkHttpClient

  @Before
  fun setUp() {
    server = MockWebServer().also { it.start() }
    client = OkHttpClient()
  }

  @After
  fun tearDown() {
    server.close()
    client.dispatcher.executorService.shutdown()
    client.connectionPool.evictAll()
  }

  @Test
  fun sourceWithoutJarSendsNoCookieAndStoresNothing() = runTest {
    server.dispatcher = echoCookieDispatcher()
    val _ = OkHttpSandboxHttp(client).request("GET", server.url("/probe").toString(), "{}")

    val request = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    assertNull(request.headers["Cookie"], "a null jar must not invent a Cookie header")
  }

  @Test
  fun storedCookieReachesTheRequest() = runTest {
    server.dispatcher = echoCookieDispatcher()
    val jar = FakeJar("session=from-jar")

    val response = OkHttpSandboxHttp(client, jar)
      .request("GET", server.url("/probe").toString(), "{}")

    val request = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    assertEquals("session=from-jar", request.headers["Cookie"])
    assertEquals("Got Cookie=session=from-jar", response.bodyText())
  }

  @Test
  fun responseCookiesArePersistedForTheNextRequest() = runTest {
    server.dispatcher = echoCookieDispatcher()
    val jar = FakeJar()

    val _ = OkHttpSandboxHttp(client, jar).request("GET", server.url("/probe").toString(), "{}")

    assertEquals(1, jar.stored.size)
    assertEquals(server.url("/probe").toString().substringBefore('?'), jar.stored.single().first)
    assertEquals(listOf("session=set-by-server; Path=/; HttpOnly"), jar.stored.single().second)
  }

  @Test
  fun scriptSuppliedCookieIsNotOverriddenByTheJar() = runTest {
    server.dispatcher = echoCookieDispatcher()
    val jar = FakeJar("session=from-jar")
    val options = buildJsonObject {
      putJsonObject("headers") { put("Cookie", "session=explicit") }
    }

    val _ = OkHttpSandboxHttp(client, jar).request("GET", server.url("/probe").toString(), options.toString())

    val request = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    assertEquals("session=explicit", request.headers["Cookie"])
  }

  @Test
  fun lowercaseScriptCookieHeaderAlsoWins() = runTest {
    server.dispatcher = echoCookieDispatcher()
    val jar = FakeJar("session=from-jar")
    val options = buildJsonObject {
      putJsonObject("headers") { put("cookie", "session=explicit") }
    }

    val _ = OkHttpSandboxHttp(client, jar).request("GET", server.url("/probe").toString(), options.toString())

    val request = assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
    assertEquals("session=explicit", request.headers["Cookie"])
  }

  private fun echoCookieDispatcher(): Dispatcher = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
      val cookie = request.headers["Cookie"]
      return MockResponse.Builder()
        .body("Got Cookie=${cookie.orEmpty()}")
        .addHeader("Set-Cookie", "session=set-by-server; Path=/; HttpOnly")
        .build()
    }
  }

  private fun String.bodyText(): String = Json.parseToJsonElement(this).jsonObject["body"]!!.jsonPrimitive.content

  private class FakeJar(initial: String = "") : SourceCookieJar {
    var value: String = initial
    val stored = mutableListOf<Pair<String, List<String>>>()

    override fun get(url: String): String = value

    override fun store(
      url: String,
      setCookies: List<String>,
    ) {
      stored += url to setCookies
    }

    override fun clear() {
      value = ""
    }
  }
}
