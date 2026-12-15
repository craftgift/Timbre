package voice.core.extension

import android.webkit.CookieManager
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import voice.core.extension.engine.SourceProfile

/**
 * Drives the login of one extension source: opens nothing itself (the UI owns
 * the WebView), verifies the resulting session through the script's own
 * `checkLogin()`, and keeps the account state.
 *
 * The account password never crosses this class: the UI only hands over the
 * cookie header of the WebView session the user produced on the real site.
 */
@Inject
@SingleIn(AppScope::class)
public class ExtensionAuthService internal constructor(
  private val engineProvider: ExtensionEngineProvider,
  private val session: ExtensionSessionStore,
) {

  public fun account(sourceId: String): ExtensionAccount? = session.account(sourceId)

  /** Logged-in sources, keyed by source id; drives the extension list UI. */
  public val accounts: StateFlow<Map<String, ExtensionAccount>> get() = session.accounts

  /** What the script declared about its login page, or null when unsupported. */
  public suspend fun profile(sourceId: String): SourceProfile =
    engineProvider.useEngine(sourceId) { it.profile }

  /**
   * Stores the cookies the WebView collected, then asks the source to verify
   * them. Returns the nickname the script reported; throws when the script
   * says the session is not valid.
   */
  public suspend fun completeLogin(
    sourceId: String,
    loginUrl: String,
    cookieHeader: String,
  ): String {
    session.importCookies(sourceId, loginUrl, cookieHeader)
    val raw = engineProvider.useEngine(sourceId) { it.invoke("login", "{}") }
    val nickname = nicknameOf(raw)
    session.setAccount(sourceId, nickname)
    return nickname
  }

  /**
   * Drops the source's cookies and account and expires the same cookies in the
   * WebView, otherwise the next visit to the login page would still be signed
   * in. Other sources and the cloud-drive logins are untouched.
   */
  public suspend fun logout(sourceId: String) {
    val cookies = session.cookiesOf(sourceId)
    session.clearSource(sourceId)
    if (cookies.isEmpty()) return
    withContext(Dispatchers.Main) {
      val manager = CookieManager.getInstance()
      cookies.map { it.domain }.distinct().forEach { domain ->
        cookies.filter { it.domain == domain }.forEach { cookie ->
          manager.setCookie(domain.origin(), cookie.expired())
          manager.setCookie(domain.origin(), cookie.expiredWithDomain())
        }
      }
      manager.flush()
    }
  }

  private fun nicknameOf(raw: String): String {
    val element = runCatching { Json.parseToJsonElement(raw) }.getOrNull()
    val text = (element as? JsonPrimitive)?.contentOrNull?.trim()
    return text?.takeUnless { it.isEmpty() || it == "true" } ?: DEFAULT_NICKNAME
  }

  private fun String.origin(): String = "https://$this/"

  private fun StoredCookie.expired(): String = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path"

  private fun StoredCookie.expiredWithDomain(): String =
    "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=$path; Domain=$domain"

  private companion object {
    private const val DEFAULT_NICKNAME = "已登录"
  }
}
