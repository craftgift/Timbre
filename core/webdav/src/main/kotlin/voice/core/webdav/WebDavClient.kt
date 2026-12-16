package voice.core.webdav

import android.annotation.SuppressLint
import android.util.Base64
import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import voice.core.data.MAX_ID3_BYTES
import voice.core.data.readId3Header
import voice.core.logging.api.Logger
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

public sealed class WebDavProbeResult {
  /** The server is reachable and authenticated. [rangeSupported] reports GET Range support. */
  public class Success(public val rangeSupported: Boolean) : WebDavProbeResult()

  public data object AuthError : WebDavProbeResult()

  /** Credentials were accepted or absent but the server refused access (403). */
  public data object Forbidden : WebDavProbeResult()

  public data object CertificateError : WebDavProbeResult()

  public data object NetworkError : WebDavProbeResult()

  public class Other(public val message: String) : WebDavProbeResult()
}

@SingleIn(AppScope::class)
@Inject
public class WebDavClient {

  private val plainClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(10, TimeUnit.SECONDS)
      .readTimeout(30, TimeUnit.SECONDS)
      .build()
  }

  private val trustAllClient: OkHttpClient by lazy {
    val sslContext = SSLContext.getInstance("TLS")
    sslContext.init(null, arrayOf<TrustManager>(TrustAllX509TrustManager), SecureRandom())
    plainClient.newBuilder()
      .sslSocketFactory(sslContext.socketFactory, TrustAllX509TrustManager)
      .hostnameVerifier { _, _ -> true }
      .build()
  }

  /** Short-lived browse listings, bounded by both directory and resource counts. */
  private val listingCache = mutableMapOf<String, Pair<Long, List<WebDavResource>>>()

  // Guarded by listingCache. Only the latest in-flight request may cache its result.
  private val listingRequests = mutableMapOf<String, Any>()

  /**
   * Servers that answered a Digest challenge before. Their requests skip the
   * pre-emptive Basic header (which a Digest-only server would reject with a
   * wasted 401 round trip, leaking reversibly-encoded credentials on plain
   * http) and go straight to the Digest handshake.
   *
   * Keyed by origin rather than by [WebDavServer.id]: a connection test builds a
   * synthetic server record with a fixed id, so an id-keyed set would leak one
   * server's learned Digest handshake into every later Basic connection test.
   */
  private val digestOnlyOrigins = ConcurrentHashMap.newKeySet<String>()

  /** The authentication scope a learned scheme applies to: scheme, host and port. */
  private fun authScope(server: WebDavServer): String {
    val url = runCatching { server.baseUrl.toHttpUrl() }.getOrNull() ?: return server.baseUrl
    return "${url.scheme}://${url.host}:${url.port}"
  }

  private fun listingKey(
    server: WebDavServer,
    url: String,
  ): String = "${server.id}::$url"

  /** Drops all cached listings of one server, e.g. after its credentials or url changed. */
  public fun invalidateListingsForServer(server: WebDavServer) {
    invalidateBackupListingsForServer(server.id)
    // the auth scheme may have changed with the credentials, so re-learn it
    digestOnlyOrigins.remove(authScope(server))
  }

  /** Drops all cached listings of one server; the learned auth scheme is kept. */
  public fun invalidateListingsForServer(serverId: String) {
    invalidateBackupListingsForServer(serverId)
  }

  /** Drops backup listing cache entries without changing learned authentication behavior. */
  internal fun invalidateBackupListingsForServer(serverId: String) {
    synchronized(listingCache) {
      listingCache.keys.removeAll { it.startsWith("$serverId::") }
      listingRequests.keys.removeAll { it.startsWith("$serverId::") }
    }
  }

  /**
   * Returns a client configured for one server. A fresh authenticator-bearing
   * client is cheap (it shares OkHttp's connection pool with the base client)
   * and keeps credentials scoped to the server that is being accessed.
   */
  public fun clientFor(
    server: WebDavServer,
    password: String,
  ): OkHttpClient {
    val base = if (server.trustAllCertificates) trustAllClient else plainClient
    return base.newBuilder()
      .authenticator(
        WebDavDigestAuthenticator(server.baseUrl.toHttpUrl(), server.username, password) {
          digestOnlyOrigins.add(authScope(server))
        },
      )
      .build()
  }

  public fun basicAuth(
    username: String,
    password: String,
  ): String {
    val credentials = "$username:$password"
    return "Basic " + Base64.encodeToString(credentials.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
  }

  public fun authHeader(
    server: WebDavServer,
    password: String,
  ): String = basicAuth(server.username, password)

  /**
   * The Authorization header to send pre-emptively, or null when the server
   * is known to speak Digest: sending Basic there would cost a wasted 401
   * round trip on every request. The Digest handshake still answers the
   * challenge when it arrives.
   */
  public fun preemptiveAuthHeader(
    server: WebDavServer,
    password: String,
  ): String? {
    return if (digestOnlyOrigins.contains(authScope(server))) {
      null
    } else {
      authHeader(server, password)
    }
  }

  /** Lists the children of [url]. The directory itself is not part of the result. */
  public suspend fun list(
    server: WebDavServer,
    password: String,
    url: String,
    refresh: Boolean = false,
  ): List<WebDavResource> {
    val key = listingKey(server, url)
    val request = Any()
    synchronized(listingCache) {
      if (refresh) listingCache.remove(key)
      val cached = listingCache[key]
      if (cached != null && System.currentTimeMillis() - cached.first < LISTING_TTL_MS) {
        return cached.second
      }
      listingRequests[key] = request
    }
    try {
      val resources = propfind(server, password, url, depth = 1)
        .filterNot { it.url == url || it.url == "$url/" }
      kotlin.coroutines.coroutineContext.ensureActive()
      synchronized(listingCache) {
        if (listingRequests[key] === request) cacheListing(key, resources)
      }
      return resources
    } finally {
      synchronized(listingCache) {
        if (listingRequests[key] === request) listingRequests.remove(key)
      }
    }
  }

  private fun cacheListing(
    key: String,
    resources: List<WebDavResource>,
  ) {
    val now = System.currentTimeMillis()
    listingCache.entries.removeAll { it.key == key || now - it.value.first >= LISTING_TTL_MS }
    if (resources.size > LISTING_CACHE_MAX_RESOURCES) return
    var resourceCount = listingCache.values.sumOf { it.second.size }
    while (listingCache.size >= LISTING_CACHE_MAX_ENTRIES || resourceCount + resources.size > LISTING_CACHE_MAX_RESOURCES) {
      val oldest = listingCache.entries.minByOrNull { it.value.first } ?: break
      resourceCount -= oldest.value.second.size
      listingCache.remove(oldest.key)
    }
    listingCache[key] = now to resources
  }

  /** Fresh backup listing; neither redirects nor foreign absolute hrefs can change its destination. */
  internal suspend fun listBackupResources(
    server: WebDavServer,
    password: String,
    url: String,
  ): List<WebDavResource> {
    invalidateBackupListingsForServer(server.id)
    return propfindRequest(server, password, url.trimEnd('/') + "/", depth = 1, backup = true)
  }

  internal suspend fun saveFolderResource(
    server: WebDavServer,
    password: String,
    url: String,
  ): WebDavResource? = propfindRequest(server, password, url, depth = 0, backup = true).singleOrNull()

  /** Deletes the listed version of one backup URL. A missing file is already deleted. */
  public suspend fun delete(
    server: WebDavServer,
    password: String,
    url: String,
    expected: WebDavWriteCondition.MatchingEntityTag,
  ): Unit = withContext(Dispatchers.IO) {
    val builder = Request.Builder().url(url).delete()
      .header("Cache-Control", "no-cache")
      .header("If-Match", expected.value)
    preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
    try {
      backupClientFor(server, password).await(builder.build()).use { response ->
        when (response.code) {
          200, 204, 404 -> Unit
          401 -> throw WebDavException.Auth(url)
          403 -> throw WebDavException.Forbidden(url)
          else -> throw WebDavException.Http(response.code, url)
        }
      }
    } finally {
      invalidateBackupListingsForServer(server.id)
    }
  }

  /** Fetches the properties of a single resource. */
  public suspend fun resource(
    server: WebDavServer,
    password: String,
    url: String,
  ): WebDavResource? {
    // the listing cache holds the CHILDREN of a collection (depth 1, without
    // the collection itself), so it cannot answer a depth 0 lookup of the
    // resource itself
    return propfind(server, password, url, depth = 0).firstOrNull()
  }

  private fun backupClientFor(
    server: WebDavServer,
    password: String,
  ): OkHttpClient = clientFor(server, password).newBuilder().followRedirects(false).followSslRedirects(false).build()

  /**
   * Uploads [bytes] to [url], replacing whatever is stored there.
   *
   * The caller has to make sure the parent collection exists: a PUT into a
   * missing collection is answered with `409 Conflict` by most servers.
   */
  public suspend fun put(
    server: WebDavServer,
    password: String,
    url: String,
    bytes: ByteArray,
    contentType: String,
  ): Unit = putBody(server, password, url, bytes.toRequestBody(contentType.toMediaType()), createOnly = false)

  private suspend fun putBody(
    server: WebDavServer,
    password: String,
    url: String,
    body: RequestBody,
    createOnly: Boolean,
  ): Unit = withContext(Dispatchers.IO) {
    val builder = Request.Builder()
      .url(url)
      .put(body)
    if (createOnly) builder.header("If-None-Match", "*")
    preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
    backupClientFor(server, password).await(builder.build()).use { response ->
      if (createOnly && response.code == 403) throw DavSaveException(DavSaveException.Reason.WRITE_DENIED)
      when (response.code) {
        in 200..299 -> Unit
        401 -> throw WebDavException.Auth(url)
        403 -> throw WebDavException.Forbidden(url)
        else -> throw WebDavException.Http(response.code, url)
      }
    }
  }

  /** Stages a backup, then commits only if the destination still satisfies [condition]. */
  public suspend fun putAtomically(
    server: WebDavServer,
    password: String,
    url: String,
    bytes: ByteArray,
    contentType: String,
    condition: WebDavWriteCondition = WebDavWriteCondition.Unconditional,
  ): Unit = putAtomically(server, password, url, bytes, contentType, condition) { true }

  /** Stages a backup and commits only if [beforeCommit] still authorizes the destination. */
  public suspend fun putAtomically(
    server: WebDavServer,
    password: String,
    url: String,
    bytes: ByteArray,
    contentType: String,
    condition: WebDavWriteCondition,
    beforeCommit: suspend () -> Boolean,
  ): Unit = stageAndMove(server, password, url, condition, beforeCommit) { temporaryUrl ->
    put(server, password, temporaryUrl, bytes, contentType)
  }

  internal suspend fun saveFile(
    server: WebDavServer,
    password: String,
    url: String,
    body: RequestBody,
    beforeCommit: suspend () -> Boolean,
  ): Unit = stageAndMove(server, password, url, WebDavWriteCondition.Missing, beforeCommit, saving = true) { temporaryUrl ->
    putBody(server, password, temporaryUrl, body, createOnly = true)
  }

  private suspend fun stageAndMove(
    server: WebDavServer,
    password: String,
    url: String,
    condition: WebDavWriteCondition,
    beforeCommit: suspend () -> Boolean,
    saving: Boolean = false,
    stage: suspend (String) -> Unit,
  ): Unit = withContext(Dispatchers.IO) {
    val targetUrl = url.toHttpUrl()
    val destination = targetUrl.toString()
    val temporaryUrl = targetUrl.newBuilder()
      .removePathSegment(targetUrl.pathSegments.lastIndex)
      .addPathSegment(".timbre-${java.util.UUID.randomUUID()}.upload")
      .build().toString()
    var committed = false
    var cleanUp = !saving
    try {
      try {
        stage(temporaryUrl)
      } catch (e: CancellationException) {
        throw e
      } catch (e: WebDavException) {
        // The server answered with an error status without creating the
        // staging file; a DELETE would only add a pointless round trip.
        throw e
      } catch (e: DavSaveException) {
        throw e
      } catch (e: IOException) {
        // A network failure mid-upload can leave a partial staging file on
        // the server - try to remove it even when this is a saving transfer.
        cleanUp = true
        throw e
      }
      cleanUp = true
      if (!beforeCommit()) throw IOException("The backup destination changed before commit")
      val builder = Request.Builder().url(temporaryUrl)
        .method("MOVE", null)
        .header("Destination", destination)
        .header("Overwrite", if (condition == WebDavWriteCondition.Missing) "F" else "T")
        .header("Cache-Control", "no-cache")
      if (condition is WebDavWriteCondition.MatchingEntityTag) {
        // A tagged DAV If condition applies to the destination, not the staging file.
        builder.header("If", "<$destination> ([${condition.value}])")
      }
      preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
      backupClientFor(server, password).await(builder.build()).use { response ->
        if (saving && response.code == 403) throw DavSaveException(DavSaveException.Reason.WRITE_DENIED)
        when (response.code) {
          200, 201, 204 -> committed = true
          401 -> throw WebDavException.Auth(url)
          403 -> throw WebDavException.Forbidden(url)
          405, 501 -> {
            if (saving) throw WebDavException.Http(response.code, url)
            throw IOException("The backup server does not support WebDAV MOVE. The existing backup was kept.")
          }
          else -> throw WebDavException.Http(response.code, url)
        }
      }
    } finally {
      if (!committed && cleanUp) {
        // Clean only our unique staging file, including after cancellation. Never delete the target.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
          val _ = kotlinx.coroutines.withTimeoutOrNull(5_000L) {
            try {
              val builder = Request.Builder().url(temporaryUrl).delete()
              preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
              backupClientFor(server, password).await(builder.build()).close()
            } catch (e: Exception) {
              Logger.w(e, "Could not remove a staged backup")
            }
          }
        }
      }
    }
  }

  internal suspend fun downloadTrackFile(
    server: WebDavServer,
    password: String,
    url: String,
    target: File,
    expected: Long,
    limit: Long = Long.MAX_VALUE,
  ) {
    val request = Request.Builder().url(url).header("Accept-Encoding", "identity").header("Cache-Control", "no-cache")
    preemptiveAuthHeader(server, password)?.let { request.header("Authorization", it) }
    val call = backupClientFor(server, password).newCall(request.build())
    call.awaitResponse().use { response ->
      when (response.code) {
        200 -> Unit
        401, 403 -> throw DavSaveException(DavSaveException.Reason.AUTH)
        404 -> throw DavSaveException(DavSaveException.Reason.MISSING)
        in 500..599 -> throw DavSaveException(DavSaveException.Reason.NETWORK)
        else -> throw DavSaveException(DavSaveException.Reason.UNSUPPORTED)
      }
      val length = response.body.contentLength()
      if (response.header("Content-Range") != null || !(response.header("Content-Encoding") ?: "identity").equals("identity", true) ||
        length == 0L || length > limit || (expected > 0 && length >= 0 && length != expected)
      ) {
        throw DavSaveException(DavSaveException.Reason.UNSUPPORTED)
      }
      kotlinx.coroutines.coroutineScope {
        val download = async(Dispatchers.IO) {
          val input = response.body.byteStream()
          val buffer = ByteArray(64 * 1024)
          val required = expected.takeIf { it > 0 } ?: length
          var total = 0L
          target.outputStream().use { output ->
            while (true) {
              ensureActive()
              val count = input.read(buffer)
              if (count == -1) break
              total += count
              if (total > limit || (required > 0 && total > required)) throw IOException("Unexpected track length")
              output.write(buffer, 0, count)
            }
          }
          if (total == 0L || (required > 0 && total != required)) throw IOException("Incomplete track")
        }
        try {
          download.await()
        } finally {
          if (!kotlin.coroutines.coroutineContext.isActive) call.cancel()
        }
      }
    }
  }

  internal suspend fun readTrackHeader(
    server: WebDavServer,
    password: String,
    url: String,
  ): ByteArray? {
    val request = Request.Builder().url(url)
      .header("Range", "bytes=0-${MAX_ID3_BYTES - 1}")
      .header("Accept-Encoding", "identity")
    preemptiveAuthHeader(server, password)?.let { request.header("Authorization", it) }
    val call = backupClientFor(server, password).newCall(request.build())
    return call.awaitResponse().use { response ->
      if (response.code != 200 && !(response.code == 206 && response.header("Content-Range")?.startsWith("bytes 0-") == true)) {
        return@use null
      }
      kotlinx.coroutines.coroutineScope {
        val read = async(Dispatchers.IO) { response.body.byteStream().readId3Header() }
        try {
          read.await()
        } finally {
          if (!kotlin.coroutines.coroutineContext.isActive || response.code == 200) call.cancel()
        }
      }
    }
  }

  /** Downloads [url]. Returns null when missing; [maxBytes] bounds untrusted backup input. */
  public suspend fun getBytes(
    server: WebDavServer,
    password: String,
    url: String,
    maxBytes: Long = Long.MAX_VALUE,
  ): ByteArray? = getVersionedBytes(server, password, url, maxBytes)?.bytes

  /** Reads content and its validator together, so a later conditional write uses that exact version. */
  public suspend fun getVersionedBytes(
    server: WebDavServer,
    password: String,
    url: String,
    maxBytes: Long,
  ): WebDavVersionedBytes? = withContext(Dispatchers.IO) {
    require(maxBytes > 0) { "The download limit must be positive" }
    val builder = Request.Builder()
      .url(url)
      .header("Cache-Control", "no-cache")
      .get()
    preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
    val call = backupClientFor(server, password).newCall(builder.build())
    call.awaitResponse().use { response ->
      when (response.code) {
        200 -> {
          if (response.body.contentLength() > maxBytes) throw IOException("The backup exceeds the size limit")
          kotlinx.coroutines.coroutineScope {
            val download = async(Dispatchers.IO) {
              try {
                val bytes = response.body.byteStream().use { input ->
                  val output = java.io.ByteArrayOutputStream()
                  val buffer = ByteArray(8 * 1024)
                  var total = 0L
                  while (true) {
                    kotlin.coroutines.coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > maxBytes) throw IOException("The backup exceeds the size limit")
                    output.write(buffer, 0, count)
                  }
                  output.toByteArray()
                }
                WebDavVersionedBytes(bytes, response.header("ETag"))
              } catch (e: IOException) {
                kotlin.coroutines.coroutineContext.ensureActive()
                throw e
              }
            }
            try {
              download.await()
            } finally {
              // Cancel the socket before waiting for a cancelled body reader to finish.
              if (!kotlin.coroutines.coroutineContext.isActive) call.cancel()
            }
          }
        }
        404 -> null
        401 -> throw WebDavException.Auth(url)
        403 -> throw WebDavException.Forbidden(url)
        else -> throw WebDavException.Http(response.code, url)
      }
    }
  }

  public suspend fun probe(
    server: WebDavServer,
    password: String,
    url: String,
  ): WebDavProbeResult {
    return try {
      val resources = propfind(server, password, url, depth = 1)
      val file = resources.firstOrNull { !it.isDirectory }
      val rangeSupported = if (file != null) {
        rangeProbe(server, password, file.url)
      } else {
        true
      }
      WebDavProbeResult.Success(rangeSupported)
    } catch (e: WebDavException.Auth) {
      WebDavProbeResult.AuthError
    } catch (e: WebDavException.Forbidden) {
      WebDavProbeResult.Forbidden
    } catch (e: WebDavException.NotFound) {
      WebDavProbeResult.Other("404 $url")
    } catch (e: WebDavException) {
      WebDavProbeResult.Other(e.message ?: "error")
    } catch (e: SSLException) {
      Logger.w(e, "WebDav probe certificate error")
      WebDavProbeResult.CertificateError
    } catch (e: IOException) {
      Logger.w(e, "WebDav probe network error")
      WebDavProbeResult.NetworkError
    }
  }

  private suspend fun rangeProbe(
    server: WebDavServer,
    password: String,
    fileUrl: String,
  ): Boolean {
    return try {
      val builder = Request.Builder()
        .url(fileUrl)
        .header("Range", "bytes=0-0")
      preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
      val request = builder.build()
      clientFor(server, password).await(request).use { response ->
        response.code == 206 || response.code == 200
      }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (e is SSLException || findCause<SSLException>(e) != null) throw e
      Logger.w(e, "WebDav range probe failed for $fileUrl")
      true
    }
  }

  private suspend fun propfind(
    server: WebDavServer,
    password: String,
    url: String,
    depth: Int,
  ): List<WebDavResource> {
    return propfindOnce(server, password, url, depth).fold(
      onSuccess = { it },
      onFailure = { error ->
        if (error is CancellationException) throw error
        // Only for a few responses it is worth asking again in the trailing
        // slash form of the url: an offline server (or a rejected password)
        // fails the same way twice and would only double the timeout. Book ids
        // drop the trailing slash of a collection (see `normalizeRemoteUrl`),
        // so the request is repeated before the resource is given up.
        if (!error.isWorthRetryingWithSlash() || url.endsWith("/")) throw error
        Logger.d("Retrying the propfind of $url with a trailing slash: $error")
        propfindOnce(server, password, "$url/", depth).getOrElse { retryError ->
          throw retryError
        }
      },
    )
  }

  private suspend fun propfindOnce(
    server: WebDavServer,
    password: String,
    url: String,
    depth: Int,
  ): Result<List<WebDavResource>> {
    return try {
      Result.success(propfindRequest(server, password, url, depth))
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  /**
   * A server that only serves a collection in its trailing slash form answers
   * the slash-less form with a redirect or with a 404. The http client follows
   * the redirect of the collection as a GET, so what arrives here is a plain
   * `200` (with a body that is no multistatus) instead of a `207`.
   */
  private fun Throwable.isWorthRetryingWithSlash(): Boolean {
    return when (this) {
      is WebDavException.NotFound -> true
      is WebDavException.Http -> code == 200 || code == 404 || code == 405
      else -> false
    }
  }

  private suspend fun propfindRequest(
    server: WebDavServer,
    password: String,
    url: String,
    depth: Int,
    backup: Boolean = false,
  ): List<WebDavResource> = withContext(Dispatchers.IO) {
    val builder = Request.Builder()
      .url(url)
      .header("Depth", depth.toString())
      .method("PROPFIND", null)
    preemptiveAuthHeader(server, password)?.let { builder.header("Authorization", it) }
    if (backup) builder.header("Cache-Control", "no-cache")
    val request = builder.build()
    val transport = if (backup) backupClientFor(server, password) else clientFor(server, password)
    val call = transport.newCall(request)
    call.awaitResponse().use { response ->
      when (response.code) {
        207 -> {
          val body = readBoundedBody(response, url, call)
          if (backup) validateBackupHrefs(body, url)
          MultiStatusParser.parse(
            StringReader(body),
            baseUrl = url,
            rootUrl = rootUrl(url),
            skipSelf = depth == 1,
            allowUnnamedRoot = backup && depth == 0,
          )
        }
        401 -> throw WebDavException.Auth(url)
        403 -> throw WebDavException.Forbidden(url)
        404 -> throw WebDavException.NotFound(url)
        else -> throw WebDavException.Http(response.code, url)
      }
    }
  }

  /**
   * Reads a multistatus body with a hard size limit. The declared length is
   * rejected up front, and the stream is counted as it is read because a server
   * may omit or understate `Content-Length`.
   */
  private suspend fun readBoundedBody(
    response: Response,
    url: String,
    call: Call,
  ): String {
    if (response.body.contentLength() > MAX_MULTISTATUS_BYTES) {
      throw IOException("The DAV listing at $url exceeds the size limit")
    }
    return kotlinx.coroutines.coroutineScope {
      val read = async(Dispatchers.IO) {
        response.body.byteStream().use { input ->
          val output = java.io.ByteArrayOutputStream()
          val buffer = ByteArray(8 * 1024)
          var total = 0L
          while (true) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_MULTISTATUS_BYTES) {
              throw IOException("The DAV listing at $url exceeds the size limit")
            }
            output.write(buffer, 0, count)
          }
          output.toByteArray().decodeToString()
        }
      }
      try {
        read.await()
      } finally {
        if (!kotlin.coroutines.coroutineContext.isActive) call.cancel()
      }
    }
  }

  private fun validateBackupHrefs(
    body: String,
    url: String,
  ) {
    val folder = url.toHttpUrl()
    val parser = XmlPullParserFactory.newInstance().newPullParser()
    parser.setInput(StringReader(body))
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
      if (event == XmlPullParser.START_TAG && parser.name.substringAfter(':') == "href") {
        val href = parser.nextText().trim()
        val uri = java.net.URI(href)
        require(href.isNotEmpty() && uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null) {
          "Invalid backup listing URL"
        }
        require(uri.rawPath.orEmpty().split('/').all(::isSafeBackupPathSegment)) { "Invalid backup listing path" }
        if (uri.isAbsolute) {
          val resource = href.toHttpUrl()
          require(
            (href.startsWith("http://") || href.startsWith("https://")) &&
              resource.scheme == folder.scheme && resource.host == folder.host && resource.port == folder.port,
          ) {
            "A backup listing points outside its server"
          }
        } else {
          require(uri.rawAuthority == null) { "A backup listing points outside its server" }
        }
      }
      event = parser.next()
    }
  }

  /** The origin of [url]: `scheme://host[:port]`. */
  private fun rootUrl(url: String): String {
    val uri = url.toUri()
    val authority = uri.encodedAuthority ?: return url
    return "${uri.scheme}://$authority"
  }

  private inline fun <reified T : Throwable> findCause(throwable: Throwable): T? {
    var current: Throwable? = throwable
    while (current != null) {
      if (current is T) return current
      current = current.cause
    }
    return null
  }

  private suspend fun OkHttpClient.await(request: Request): Response = newCall(request).awaitResponse()

  private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(
      object : Callback {
        override fun onFailure(
          call: Call,
          e: IOException,
        ) {
          if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(
          call: Call,
          response: Response,
        ) {
          if (continuation.isActive) continuation.resume(response) else response.close()
        }
      },
    )
  }

  private companion object {
    const val LISTING_TTL_MS = 30_000L
    const val LISTING_CACHE_MAX_ENTRIES = 256
    const val LISTING_CACHE_MAX_RESOURCES = 20_000

    /**
     * A multistatus body is read fully into memory before it is parsed, so the
     * size has to be bounded: the input comes from the server. A listing of
     * [LISTING_CACHE_MAX_RESOURCES] entries is far below this, while an error
     * page or a hostile response cannot exhaust the heap.
     */
    const val MAX_MULTISTATUS_BYTES = 8L * 1024L * 1024L
  }
}

private val invalidBackupPercentEscape = Regex("%(?![0-9a-fA-F]{2})")

internal fun strictBackupUrl(value: String): okhttp3.HttpUrl? {
  val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
  if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
  if (!uri.rawPath.orEmpty().split('/').all(::isSafeBackupPathSegment)) return null
  return value.toHttpUrlOrNull()
}

internal fun isSafeBackupPathSegment(segment: String): Boolean {
  return generateSequence(segment) { value ->
    // A decoded filename may contain a literal percent; keep it while inspecting nested escapes.
    android.net.Uri.decode(value.replace(invalidBackupPercentEscape, "%25")).takeIf { it != value }
  }.all { decoded ->
    decoded != "." && decoded != ".." && decoded.none { it == '/' || it == '\\' || it.code < 32 || it.code == 127 }
  }
}

/**
 * Opt-in per server for self-signed certificates: the user explicitly enables
 * "trust all certificates" in the server settings, so disabling certificate
 * validation here is intended and lint-suppressed at the declaration level.
 */
@SuppressLint("CustomX509TrustManager")
private object TrustAllX509TrustManager : X509TrustManager {
  override fun checkClientTrusted(
    chain: Array<X509Certificate>,
    authType: String,
  ) = Unit

  override fun checkServerTrusted(
    chain: Array<X509Certificate>,
    authType: String,
  ) = Unit

  override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
}
