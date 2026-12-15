package voice.core.extension.engine

/**
 * Cookie storage a source's http requests share with the host's WebView.
 *
 * The engine never persists anything itself and is a plain JVM module, so the
 * actual storage (and its per-source isolation) is supplied by the Android
 * layer. A null jar keeps [OkHttpSandboxHttp] byte-for-byte identical to the
 * cookie-less behavior that existed before this interface.
 *
 * Reads and writes are synchronous on purpose: the jar sits in the request
 * path and is also exposed to scripts through `cookies()` / `setPref()`, which
 * source scripts call synchronously. Implementations keep the data in memory
 * and persist it in the background.
 */
public interface SourceCookieJar {

  /** Cookie header value for [url] (`"a=1; b=2"`), or an empty string. */
  public fun get(url: String): String

  /**
   * Stores the raw `Set-Cookie` header values of a response to [url]. Passing
   * a header that expires a cookie removes it.
   */
  public fun store(
    url: String,
    setCookies: List<String>,
  )

  public fun clear()
}
