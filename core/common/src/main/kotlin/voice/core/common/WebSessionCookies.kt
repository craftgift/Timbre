package voice.core.common

import java.net.URI

/**
 * Two-label public suffixes that would otherwise look like a registrable
 * domain (`m.example.com.cn` must widen to `example.com.cn`, not `com.cn`).
 */
private val SECOND_LEVEL_SUFFIXES = setOf(
  "com.cn", "net.cn", "org.cn", "gov.cn", "edu.cn",
  "co.uk", "org.uk", "com.au", "com.hk", "com.tw", "com.sg", "co.jp", "co.kr",
)

/**
 * Registrable domain of [host], without okhttp's `topPrivateDomain()`: that
 * one reads a bundled public-suffix resource which this app does not ship,
 * and it throws on Android instead of degrading.
 */
public fun registrableDomain(host: String): String {
  if (host.isEmpty() || host.contains(':') || host.all { it.isDigit() || it == '.' }) return host
  val labels = host.split('.')
  if (labels.size <= 2) return host
  val lastTwo = labels.takeLast(2).joinToString(".")
  val secondLevelIsSuffix = lastTwo in SECOND_LEVEL_SUFFIXES ||
    (labels.size >= 4 && labels[labels.size - 2].length <= 3)
  return if (secondLevelIsSuffix) {
    labels.takeLast(3).joinToString(".")
  } else {
    lastTwo
  }
}

/**
 * Origins whose CookieManager cookies make up one WebView session: the page
 * itself plus its registrable root ([registrableDomain]).
 *
 * `getCookie(pageUrl)` only returns cookies applicable to that exact url, and
 * sites often park their session on the parent domain (NetEase keeps `MUSIC_U`
 * on `music.163.com` while the login form lives on `y.music.163.com`), so the
 * root has to be queried as well.
 */
public fun cookieOrigins(url: String): List<String> {
  val root = runCatching {
    val uri = URI(url)
    val host = uri.host ?: return@runCatching null
    val domain = registrableDomain(host)
    if (domain.isEmpty()) null else "${uri.scheme}://$domain/"
  }.getOrNull()
  return listOfNotNull(url, root).distinct()
}

/**
 * Merges Cookie headers into one header, keyed by cookie name. Values from
 * later headers replace earlier ones: the roots are queried after the page
 * itself, so the wider-scoped session cookie wins.
 */
public fun mergeCookieHeaders(headers: List<String?>): String {
  val values = linkedMapOf<String, String>()
  headers.filterNotNull().forEach { header ->
    header.split(';').forEach { part ->
      val cookie = part.trim()
      val name = cookie.substringBefore('=')
      if (name.isNotBlank() && '=' in cookie) values[name] = cookie
    }
  }
  return values.values.joinToString("; ")
}
