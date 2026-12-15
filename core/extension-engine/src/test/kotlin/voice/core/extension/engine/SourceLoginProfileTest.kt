package voice.core.extension.engine

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The login contract is purely additive: scripts that never mention it keep
 * reporting "no login", and the host hooks degrade to no-ops when missing.
 */
class SourceLoginProfileTest {

  private lateinit var server: MockWebServer

  @BeforeTest
  fun setUp() {
    server = MockWebServer()
    server.start()
  }

  @AfterTest
  fun tearDown() {
    server.close()
  }

  private fun http(): SandboxHttp = OkHttpSandboxHttp(OkHttpClient())

  @Test
  fun sourceWithoutLoginContractStaysWithoutOne() = runTest {
    val engine = JsSourceEngine.create(
      sourceId = "legacy",
      script = "registerSource({id:'legacy', audio: () => 'https://example.invalid/a.mp3'});",
      scriptName = "legacy.js",
      http = http(),
    )
    try {
      assertFalse(engine.profile.supportsLogin)
      assertEquals(null, engine.profile.loginUrl)
      assertFalse(engine.profile.canCheckLogin)
    } finally {
      engine.close()
    }
  }

  @Test
  fun loginUrlAndCheckLoginAreReadFromTheScript() = runTest {
    val script = """
      registerSource({
        id: 'loginable',
        loginUrl: 'https://m.example.invalid/login',
        loginDesktop: true,
        checkLogin: function () { return '张三'; },
        audio: function () { return 'https://example.invalid/a.mp3'; },
      });
    """.trimIndent()
    val engine = JsSourceEngine.create("loginable", script, "loginable.js", http())
    try {
      assertEquals("https://m.example.invalid/login", engine.profile.loginUrl)
      assertTrue(engine.profile.loginDesktop)
      assertTrue(engine.profile.supportsLogin)
      // The host drives the check through the ordinary stage call.
      assertEquals("\"张三\"", engine.invoke("login", "{}"))
    } finally {
      engine.close()
    }
  }

  @Test
  fun missingCheckLoginDisablesLoginEvenWithAUrl() = runTest {
    val script = """
      registerSource({
        id: 'url-only',
        loginUrl: 'https://m.example.invalid/login',
        audio: function () { return 'https://example.invalid/a.mp3'; },
      });
    """.trimIndent()
    val engine = JsSourceEngine.create("url-only", script, "url-only.js", http())
    try {
      assertFalse(engine.profile.supportsLogin, "a login page without a verifier cannot be confirmed")
    } finally {
      engine.close()
    }
  }

  @Test
  fun hostHooksExposeCookiesAndPrefsToTheScript() = runTest {
    val prefs = HashMap<String, String>()
    val engine = JsSourceEngine.create(
      sourceId = "hooked",
      script = """
        registerSource({
          id: 'hooked',
          audio: function () {
            setPref('token', 'abc');
            return cookies('https://m.example.invalid/') + '|' + getPref('token', 'none') + '|' + getPref('absent', 'fallback');
          },
        });
      """.trimIndent(),
      scriptName = "hooked.js",
      http = http(),
      hostHooks = SourceHostHooks(
        cookies = { "SESSION=1" },
        getPref = { key -> prefs[key] },
        setPref = { key, value -> if (value == null) prefs.remove(key) else prefs[key] = value },
      ),
    )
    try {
      assertEquals("SESSION=1|abc|fallback", engine.invoke("audio", "{}").trim('"'))
      assertEquals("abc", prefs["token"])
    } finally {
      engine.close()
    }
  }

  @Test
  fun scriptsWithoutHooksDegradeInsteadOfFailing() = runTest {
    val engine = JsSourceEngine.create(
      sourceId = "nohooks",
      script = """
        registerSource({
          id: 'nohooks',
          audio: function () { return cookies('https://x.invalid/') + '|' + getPref('k', 'def'); },
        });
      """.trimIndent(),
      scriptName = "nohooks.js",
      http = http(),
    )
    try {
      assertEquals("|def", engine.invoke("audio", "{}").trim('"'))
    } finally {
      engine.close()
    }
  }

  @Test
  fun checkLoginUsesTheSharedCookieJar() = runTest {
    server.enqueue(MockResponse.Builder().body("""{"ret":200,"data":{"nickname":"听书人"}}""").build())
    val jar = object : SourceCookieJar {
      override fun get(url: String): String = "1&_token=xyz"
      override fun store(
        url: String,
        setCookies: List<String>,
      ) = Unit
      override fun clear() = Unit
    }
    val script = """
      registerSource({
        id: 'verified',
        loginUrl: 'https://m.example.invalid/login',
        checkLogin: async function () {
          const res = await http.get('${server.url("/revision/main/getCurrentUser")}');
          const json = JSON.parse(res.body);
          if (json.ret !== 200 || !json.data) throw new Error('还没有登录');
          return json.data.nickname;
        },
        audio: function () { return 'https://example.invalid/a.mp3'; },
      });
    """.trimIndent()
    val engine = JsSourceEngine.create(
      sourceId = "verified",
      script = script,
      scriptName = "verified.js",
      http = OkHttpSandboxHttp(OkHttpClient(), jar),
    )
    try {
      assertEquals("\"听书人\"", engine.invoke("login", "{}"))
      val recorded = server.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)
      assertEquals("1&_token=xyz", recorded?.headers?.get("Cookie"))
    } finally {
      engine.close()
    }
  }
}
