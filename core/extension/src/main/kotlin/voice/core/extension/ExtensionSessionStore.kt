package voice.core.extension

import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import voice.core.extension.engine.SourceCookieJar

/** One cookie owned by one source, with the attributes needed to match it. */
@Serializable
public data class StoredCookie(
  public val name: String,
  public val value: String,
  public val domain: String,
  public val path: String = "/",
  public val secure: Boolean = false,
  public val hostOnly: Boolean = true,
  public val expiresAtMillis: Long = Long.MAX_VALUE,
) {
  internal fun key(): String = "$domain|$path|$name"

  internal fun matches(
    url: HttpUrl,
    nowMillis: Long,
  ): Boolean {
    if (expiresAtMillis <= nowMillis) return false
    if (secure && !url.isHttps) return false
    val host = url.host
    val domainMatches = if (hostOnly) host == domain else host == domain || host.endsWith(".$domain")
    if (!domainMatches) return false
    val requestPath = url.encodedPath
    return path == "/" || requestPath == path || requestPath.startsWith("$path/")
  }
}

/** The verified login of one source. */
@Serializable
public data class ExtensionAccount(
  public val nickname: String,
  public val loggedInAtMillis: Long,
)

/** Everything the login feature persists, in one file and one write path. */
@Serializable
public data class ExtensionSessionState(
  public val cookies: Map<String, List<StoredCookie>> = emptyMap(),
  public val prefs: Map<String, Map<String, String>> = emptyMap(),
  public val accounts: Map<String, ExtensionAccount> = emptyMap(),
)

/**
 * Per-source cookies, settings and logged-in accounts.
 *
 * State is mirrored in memory because [SourceCookieJar] and the `cookies()` /
 * `getPref()` host hooks are synchronous (source scripts call them in the
 * middle of an expression). Disk writes are debounced: a page that rotates a
 * dozen cookies must not turn into a dozen DataStore transactions.
 *
 * Nothing here is shared between sources: a jar is always scoped by source id.
 */
@Inject
@SingleIn(AppScope::class)
public class ExtensionSessionStore internal constructor(
  private val storeFactory: ExtensionStoreFactory,
) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val store: DataStore<ExtensionSessionState> by lazy { storeFactory.session() }
  private val loaded = CompletableDeferred<Unit>()
  private val state = MutableStateFlow(ExtensionSessionState())
  private var persistJob: Job? = null

  /**
   * Guards every [state] write. Mutations that arrive before the disk state
   * has been read are queued here and replayed in arrival order right after
   * the load - otherwise the loader's wholesale assignment would silently
   * drop a login/cookie written in that window.
   */
  private val stateLock = Any()
  private val pendingMutations = ArrayDeque<(ExtensionSessionState) -> ExtensionSessionState>()

  init {
    scope.launch {
      val disk = runCatching { store.data.first() }.getOrDefault(ExtensionSessionState())
      var replayed = false
      synchronized(stateLock) {
        state.value = disk
        if (pendingMutations.isNotEmpty()) {
          while (pendingMutations.isNotEmpty()) {
            state.value = pendingMutations.removeFirst()(state.value)
          }
          replayed = true
        }
        loaded.complete(Unit)
      }
      if (replayed) schedulePersist()
    }
  }

  public val accounts: StateFlow<Map<String, ExtensionAccount>> = state
    .map { it.accounts }
    .stateIn(scope, SharingStarted.Eagerly, emptyMap())

  /** Waits until the persisted session has been read once. */
  public suspend fun awaitLoaded() {
    loaded.await()
  }

  public fun account(sourceId: String): ExtensionAccount? = state.value.accounts[sourceId]

  /** Cookies currently held for [sourceId], e.g. to expire them on logout. */
  public fun cookiesOf(sourceId: String): List<StoredCookie> = state.value.cookies[sourceId].orEmpty()

  public fun cookieJar(sourceId: String): SourceCookieJar = object : SourceCookieJar {
    override fun get(url: String): String = cookieHeader(sourceId, url)

    override fun store(
      url: String,
      setCookies: List<String>,
    ) {
      storeCookies(sourceId, url, setCookies)
    }

    override fun clear() {
      clearCookies(sourceId)
    }
  }

  public fun pref(
    sourceId: String,
    key: String,
  ): String? = state.value.prefs[sourceId]?.get(key)

  public fun setPref(
    sourceId: String,
    key: String,
    value: String?,
  ) {
    mutate { current ->
      val mine = current.prefs[sourceId].orEmpty().toMutableMap()
      if (value == null) mine.remove(key) else mine[key] = value
      current.copy(prefs = current.prefs + (sourceId to mine))
    }
  }

  /**
   * Copies a WebView cookie header into the jar after a successful login.
   *
   * The header carries no domain, so the cookie has to be widened to the
   * registrable domain of the login page, not just its host: Ximalaya signs in
   * on `m.ximalaya.com` but verifies on `www.ximalaya.com`, and audio comes
   * from further sibling hosts. Storing it as `m.ximalaya.com` made every
   * request to `www` look signed out while the WebView was visibly logged in.
   */
  public fun importCookies(
    sourceId: String,
    url: String,
    cookieHeader: String,
  ) {
    val httpUrl = url.toHttpUrlOrNull() ?: return
    val domain = registrableDomain(httpUrl.host)
    val imported = cookieHeader.split(';').mapNotNull { part ->
      val trimmed = part.trim()
      val separator = trimmed.indexOf('=')
      if (separator <= 0) return@mapNotNull null
      StoredCookie(
        name = trimmed.substring(0, separator).trim(),
        value = trimmed.substring(separator + 1).trim(),
        domain = domain,
        path = "/",
        secure = httpUrl.isHttps,
        hostOnly = false,
        expiresAtMillis = Long.MAX_VALUE,
      )
    }
    if (imported.isEmpty()) return
    mutate { current ->
      // Same-named cookies from an earlier import (possibly stored under a
      // narrower domain) are replaced rather than kept side by side.
      val merged = current.cookies[sourceId].orEmpty()
        .filterNot { old -> imported.any { it.name == old.name } }
        .associateBy { it.key() }
        .toMutableMap()
      imported.forEach { merged[it.key()] = it }
      current.copy(cookies = current.cookies + (sourceId to merged.values.toList()))
    }
  }

  public fun setAccount(
    sourceId: String,
    nickname: String,
  ) {
    mutate { current ->
      current.copy(
        accounts = current.accounts + (sourceId to ExtensionAccount(nickname, System.currentTimeMillis())),
      )
    }
  }

  /** Logs a source out: drops its cookies and account, keeps its settings. */
  public fun clearSource(sourceId: String) {
    mutate { current ->
      current.copy(
        cookies = current.cookies - sourceId,
        accounts = current.accounts - sourceId,
      )
    }
  }

  private fun cookieHeader(
    sourceId: String,
    url: String,
  ): String {
    val httpUrl = url.toHttpUrlOrNull() ?: return ""
    val now = System.currentTimeMillis()
    return state.value.cookies[sourceId].orEmpty()
      .filter { it.matches(httpUrl, now) }
      .joinToString("; ") { "${it.name}=${it.value}" }
  }

  private fun storeCookies(
    sourceId: String,
    url: String,
    setCookies: List<String>,
  ) {
    val httpUrl = url.toHttpUrlOrNull() ?: return
    val parsed = setCookies.mapNotNull { parseSetCookie(httpUrl, it) }
    if (parsed.isEmpty()) return
    val now = System.currentTimeMillis()
    mutate { current ->
      val merged = current.cookies[sourceId].orEmpty().associateBy { it.key() }.toMutableMap()
      parsed.forEach { stored ->
        if (stored.expiresAtMillis <= now) merged.remove(stored.key()) else merged[stored.key()] = stored
      }
      current.copy(cookies = current.cookies + (sourceId to merged.values.toList()))
    }
  }

  /**
   * Parses one `Set-Cookie` header.
   *
   * Deliberately not `okhttp3.Cookie.parse`: it validates the `Domain` attribute
   * against okhttp's bundled public-suffix table, and this app ships without that
   * resource — every domain-scoped cookie threw `IllegalStateException: Unable to
   * load PublicSuffixDatabase.list resource` and took the whole request down with
   * it. Cookie attributes are simple enough to read here, and a rejected suffix
   * check only costs us a cookie we would have dropped anyway.
   */
  private fun parseSetCookie(
    url: HttpUrl,
    header: String,
  ): StoredCookie? {
    val segments = header.split(';')
    val pair = segments.firstOrNull()?.trim().orEmpty()
    val separator = pair.indexOf('=')
    if (separator <= 0) return null
    val name = pair.substring(0, separator).trim()
    val value = pair.substring(separator + 1).trim()
    if (name.isEmpty()) return null

    var path = "/"
    var domain: String? = null
    var secure = false
    var maxAgeSeconds: Long? = null
    var expiresAtMillis: Long? = null
    segments.drop(1).forEach { segment ->
      val attribute = segment.trim()
      if (attribute.isEmpty()) return@forEach
      val eq = attribute.indexOf('=')
      val key = (if (eq < 0) attribute else attribute.substring(0, eq)).trim().lowercase()
      val raw = if (eq < 0) "" else attribute.substring(eq + 1).trim()
      when (key) {
        "path" -> if (raw.startsWith("/")) path = raw
        "domain" -> domain = raw.removePrefix(".").lowercase().takeIf { it.contains('.') }
        "secure" -> secure = true
        "max-age" -> maxAgeSeconds = raw.toLongOrNull()
        "expires" -> expiresAtMillis = parseHttpDate(raw)
        else -> Unit
      }
    }

    val host = url.host
    val domainMatchesHost = domain != null && (host == domain || host.endsWith(".$domain"))
    // A Domain that does not cover the response host is invalid per RFC 6265.
    if (domain != null && !domainMatchesHost) return null
    // Reject public-suffix scoping ("Domain=com") without needing the suffix table:
    // a scoped domain must contain a dot and must not be shorter than two labels.
    if (domain != null && domain.count { it == '.' } < 1) return null

    val expiresMillis = when {
      maxAgeSeconds != null && maxAgeSeconds <= 0L -> 0L
      maxAgeSeconds != null -> System.currentTimeMillis() + maxAgeSeconds * 1000L
      expiresAtMillis != null -> expiresAtMillis
      else -> Long.MAX_VALUE
    }
    return StoredCookie(
      name = name,
      value = value,
      domain = if (domainMatchesHost) domain else host,
      path = path,
      secure = secure,
      hostOnly = !domainMatchesHost,
      expiresAtMillis = expiresMillis,
    )
  }

  private fun parseHttpDate(raw: String): Long? = runCatching {
    java.time.ZonedDateTime.parse(raw, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
      .toInstant()
      .toEpochMilli()
  }.getOrNull()

  private fun clearCookies(sourceId: String) {
    mutate { current -> current.copy(cookies = current.cookies - sourceId) }
  }

  private fun mutate(block: (ExtensionSessionState) -> ExtensionSessionState) {
    val persist: Boolean
    synchronized(stateLock) {
      if (loaded.isCompleted) {
        state.value = block(state.value)
        persist = true
      } else {
        pendingMutations.addLast(block)
        persist = false
      }
    }
    if (persist) schedulePersist()
  }

  private fun schedulePersist() {
    persistJob?.cancel()
    persistJob = scope.launch {
      delay(PERSIST_DEBOUNCE_MS)
      val snapshot = state.value
      val _ = runCatching { store.updateData { snapshot } }
    }
  }

  private companion object {
    private const val PERSIST_DEBOUNCE_MS = 150L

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
    internal fun registrableDomain(host: String): String {
      if (host.isEmpty() || host.contains(':') || host.all { it.isDigit() || it == '.' }) return host
      val labels = host.split('.')
      if (labels.size <= 2) return host
      val lastTwo = labels.takeLast(2).joinToString(".")
      return if (lastTwo in SECOND_LEVEL_SUFFIXES) {
        labels.takeLast(3).joinToString(".")
      } else {
        lastTwo
      }
    }
  }
}
