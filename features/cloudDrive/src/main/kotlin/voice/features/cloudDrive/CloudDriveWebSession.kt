package voice.features.cloudDrive

import android.webkit.CookieManager
import androidx.core.net.toUri
import voice.core.cloudDrive.CloudDriveWebAuth
import voice.core.common.mergeCookieHeaders

internal class CloudDriveWebSession(private val auth: CloudDriveWebAuth) {
  fun allowed(url: String): Boolean = runCatching {
    val uri = url.toUri()
    val host = uri.host?.lowercase() ?: return@runCatching false
    uri.scheme.equals("https", ignoreCase = true) && uri.userInfo == null &&
      (uri.port == -1 || uri.port == 443) && auth.allowedDomains.any { host == it || host.endsWith(".$it") }
  }.getOrDefault(false)

  fun cookie(): String {
    val manager = CookieManager.getInstance()
    return mergeCookies(*auth.cookieOrigins.map(manager::getCookie).toTypedArray())
  }

  fun clear() {
    val manager = CookieManager.getInstance()
    auth.clearOrigins.forEach { origin ->
      val host = origin.toUri().host ?: return@forEach
      val names = manager.getCookie(origin).orEmpty().split(';').map { it.substringBefore('=').trim() }.filter { it.isNotBlank() }
      names.forEach { name ->
        val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/; Secure"
        manager.setCookie(origin, expired)
        manager.setCookie(origin, "$expired; Domain=$host")
        auth.allowedDomains.filter { host == it || host.endsWith(".$it") }.forEach { domain ->
          manager.setCookie(origin, "$expired; Domain=.$domain")
        }
      }
    }
    manager.flush()
  }

  companion object {
    fun mergeCookies(vararg headers: String?): String = mergeCookieHeaders(headers.toList())
  }
}
