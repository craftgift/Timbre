package voice.core.extension

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Cookie / settings / account persistence. Robolectric builds a real DataStore,
 * so these also guard the serialization round-trip.
 */
@RunWith(RobolectricTestRunner::class)
class ExtensionSessionStoreTest {

  private val application: Application = ApplicationProvider.getApplicationContext()
  private val store: ExtensionSessionStore
    get() = shared ?: ExtensionSessionStore(ExtensionStoreFactory(application)).also { shared = it }

  @Test
  fun cookiesGoThroughTheJarAndStayInsideOneSource() = runTest {
    store.awaitLoaded()
    val first = store.cookieJar("source-a")
    first.store("https://m.example.com/login", listOf("sid=1; Path=/; Domain=example.com"))

    assertEquals("sid=1", first.get("https://www.example.com/chapters"))
    assertEquals("", store.cookieJar("source-b").get("https://www.example.com/chapters"))
  }

  /**
   * Regression: the login page lives on `m.ximalaya.com` while its session is
   * checked on `www.ximalaya.com`. Storing the cookie under the login host made
   * every check look signed out.
   */
  @Test
  fun importedCookiesWidenToTheRegistrableDomain() = runTest {
    store.awaitLoaded()
    val jar = store.cookieJar("source-widen")
    store.importCookies("source-widen", "https://m.example.com/login", "token=abc; device=2")

    assertEquals("token=abc; device=2", jar.get("https://www.example.com/api/me"))
    assertEquals("token=abc; device=2", jar.get("https://api.example.com/api/me"))
  }

  /** A re-import must replace the old cookie instead of keeping a narrower twin. */
  @Test
  fun reimportReplacesTheSameNamedCookie() = runTest {
    store.awaitLoaded()
    val jar = store.cookieJar("source-reimport")
    jar.store("https://m.example.com/login", listOf("token=old; Path=/; Domain=m.example.com"))
    store.importCookies("source-reimport", "https://m.example.com/login", "token=new")

    assertEquals(1, store.cookiesOf("source-reimport").count { it.name == "token" })
    assertEquals("token=new", jar.get("https://www.example.com/api/me"))
  }

  @Test
  fun settingsRoundTripAndNullDeletes() = runTest {
    store.awaitLoaded()
    store.setPref("source-pref", "token", "v1")
    assertEquals("v1", store.pref("source-pref", "token"))
    assertNull(store.pref("source-other", "token"))

    store.setPref("source-pref", "token", null)
    assertNull(store.pref("source-pref", "token"))
  }

  @Test
  fun accountIsScopedBySource() = runTest {
    store.awaitLoaded()
    store.setAccount("source-acc", "开心我的快乐")

    assertEquals("开心我的快乐", store.account("source-acc")?.nickname)
    assertNull(store.account("source-none"))
    // accounts is derived on an IO collector, so wait for it to catch up.
    val accounts = store.accounts.first { it.containsKey("source-acc") }
    assertTrue(accounts.containsKey("source-acc"))
  }

  /** Logging out drops cookies and the account but keeps the source's settings. */
  @Test
  fun clearSourceKeepsSettings() = runTest {
    store.awaitLoaded()
    store.cookieJar("source-clear").store("https://example.com/", listOf("sid=1; Path=/"))
    store.setPref("source-clear", "token", "keep-me")
    store.setAccount("source-clear", "nick")

    store.clearSource("source-clear")

    assertEquals("", store.cookieJar("source-clear").get("https://example.com/"))
    assertNull(store.account("source-clear"))
    assertEquals("keep-me", store.pref("source-clear", "token"))
  }

  private companion object {
    /** One DataStore per file is a hard requirement, and JUnit builds a new test instance per method. */
    @Volatile
    private var shared: ExtensionSessionStore? = null
  }
}
