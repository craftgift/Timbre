package voice.core.online

import androidx.datastore.core.DataStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import voice.core.logging.api.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

/** The result of one chapter download, with the reason when it failed. */
internal sealed interface DownloadOutcome {
  /** The chapter is on the device. */
  data object Stored : DownloadOutcome

  /** [detail] is the raw answer (http status, content type, body head, bytes). */
  data class Failed(
    val reason: OnlineCacheFailureReason,
    val detail: String? = null,
  ) : DownloadOutcome
}

/**
 * Transfers one resolved chapter into the file cache.
 *
 * A 200 is not proof of a chapter: sources keep serving html error pages and
 * links that expire into a json error, and a truncated transfer looks like a
 * finished one. Storing those would make [OnlineChapterFileCache.isCached]
 * skip the chapter forever, so the file is only published when its bytes match
 * what the server announced and it does not start like a web page.
 *
 * Shared by the manual cache jobs and the automatic prefetch, so both write
 * the same kind of file and validate it the same way.
 */
internal class OnlineChapterDownloader(
  private val httpClient: OkHttpClient,
  private val baseUrlStore: DataStore<String>,
  private val tokenStore: DataStore<String>,
  private val fileCache: OnlineChapterFileCache,
) {

  /**
   * Downloads [stream] into the file cache, reporting the transfer so a
   * progress bar can show it. [stillWanted] is asked right before the file is
   * published: a cancelled job, a chapter switch or a cleared book must not
   * put a chapter back into a directory that is no longer wanted.
   */
  suspend fun download(
    ref: OnlineChapterRef,
    stream: ResolvedStream,
    stillWanted: () -> Boolean,
    onProgress: (written: Long, total: Long) -> Unit,
  ): DownloadOutcome = transfer(ref, stream, null, stillWanted, onProgress)

  /** Destination belongs to the export job, never the shared playback cache. */
  suspend fun export(
    ref: OnlineChapterRef,
    stream: ResolvedStream,
    destination: File,
  ): DownloadOutcome = transfer(ref, stream, destination, { true }) { _, _ -> }

  private suspend fun transfer(
    ref: OnlineChapterRef,
    stream: ResolvedStream,
    destination: File?,
    stillWanted: () -> Boolean,
    onProgress: (written: Long, total: Long) -> Unit,
  ): DownloadOutcome = withContext(Dispatchers.IO) {
    val tmp = destination ?: fileCache.tmpFileFor(ref)
    try {
      val requestUrl = OnlineStreamUrlPolicy.applyCertFallback(stream.url)
      open(requestUrl, stream.headers).use { response ->
        if (response.code != 200 && response.code != 206) {
          Logger.w("Online chapter download for $ref answered ${response.code}")
          return@withContext DownloadOutcome.Failed(
            OnlineCacheFailureReason.DOWNLOAD,
            "HTTP ${response.code} ${response.message}".trim(),
          )
        }
        if (isErrorContentType(response.body.contentType())) {
          Logger.w("Online chapter download for $ref answered ${response.body.contentType()} instead of audio")
          return@withContext DownloadOutcome.Failed(
            OnlineCacheFailureReason.NOT_AUDIO,
            "Content-Type: ${response.body.contentType()}",
          )
        }
        val expected = if (response.code == 206) {
          response.fullRangeLength() ?: return@withContext DownloadOutcome.Failed(OnlineCacheFailureReason.INCOMPLETE)
        } else {
          response.body.contentLength()
        }
        tmp.parentFile?.mkdirs()
        var written = 0L
        var rejected = false
        var rejectedHead = ""
        var lastEmit = 0L
        response.body.byteStream().use { input ->
          FileOutputStream(tmp).use { output ->
            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
            while (true) {
              coroutineContext.ensureActive()
              val read = input.read(buffer)
              if (read < 0) break
              // an expired link often answers 200 with "{" or "<!doctype":
              // checking the first chunk keeps that out of the cache
              if (written == 0L && looksLikeText(buffer, read)) {
                rejected = true
                // a cut in the middle of a UTF-8 character would end the preview
                // with a replacement char; the tail is not worth showing anyway
                rejectedHead = String(buffer, 0, minOf(read, BODY_PREVIEW_BYTES), Charsets.UTF_8)
                  .trimEnd('\uFFFD')
                break
              }
              output.write(buffer, 0, read)
              written += read
              val now = System.currentTimeMillis()
              if (now - lastEmit >= PROGRESS_INTERVAL_MS) {
                lastEmit = now
                onProgress(written, expected)
              }
            }
          }
        }
        if (rejected) {
          tmp.delete()
          return@withContext DownloadOutcome.Failed(
            OnlineCacheFailureReason.NOT_AUDIO,
            rejectedHead.trim().ifEmpty { "Content-Type: ${response.body.contentType()}" },
          )
        }
        onProgress(written, expected)
        if (written <= 0L) {
          tmp.delete()
          return@withContext DownloadOutcome.Failed(
            OnlineCacheFailureReason.DOWNLOAD,
            "HTTP ${response.code} ${response.message} · 0 bytes".trim(),
          )
        }
        if (expected > 0L && written != expected) {
          Logger.w("Online chapter download for $ref stopped at $written of $expected bytes")
          tmp.delete()
          return@withContext DownloadOutcome.Failed(
            OnlineCacheFailureReason.INCOMPLETE,
            "$written / $expected bytes",
          )
        }
        // a clear (or a newer job) may have raced this download: publishing
        // now would put a chapter back into a directory that was just emptied
        if (!stillWanted()) {
          tmp.delete()
          return@withContext DownloadOutcome.Failed(OnlineCacheFailureReason.DOWNLOAD)
        }
        coroutineContext.ensureActive()
        if (destination != null || fileCache.completeDownload(ref, stillWanted)) {
          DownloadOutcome.Stored
        } else {
          DownloadOutcome.Failed(OnlineCacheFailureReason.DOWNLOAD)
        }
      }
    } catch (e: CancellationException) {
      tmp.delete()
      throw e
    } catch (e: Exception) {
      Logger.w("Online chapter download failed for $ref: $e")
      tmp.delete()
      // a call cancelled below surfaces as an IOException: rethrow it as a
      // cancellation instead of counting the chapter as failed
      coroutineContext.ensureActive()
      if (destination != null && e is IOException) throw e
      DownloadOutcome.Failed(OnlineCacheFailureReason.DOWNLOAD, e.toString())
    }
  }

  // Some origins answer a full download with 206. Its Content-Length alone only describes the part.
  private fun Response.fullRangeLength(): Long? {
    val range = header("Content-Range")?.let { FULL_RANGE.matchEntire(it) } ?: return null
    val end = range.groupValues[1].toLongOrNull() ?: return null
    val total = range.groupValues[2].toLongOrNull() ?: return null
    return total.takeIf { it > 0 && end == it - 1 }
  }

  /**
   * Runs one download request, healing hosts whose TLS certificate is
   * unusable the same way streaming does: after a failed https handshake the
   * address is retried over plain http.
   */
  private suspend fun open(
    url: String,
    headers: Map<String, String>,
  ): Response {
    return try {
      executeCancellable(requestFor(url, headers))
    } catch (e: IOException) {
      coroutineContext.ensureActive()
      val httpUrl = OnlineStreamUrlPolicy.downgradeToHttp(url)
      if (httpUrl == null || !isCertificateProblem(e)) throw e
      Logger.w("TLS handshake failed for source host, retrying over http: ${e.message}")
      OnlineStreamUrlPolicy.rememberCertBroken(url)
      executeCancellable(requestFor(httpUrl, headers))
    }
  }

  /**
   * Executes one call, aborting it when the caller is cancelled: OkHttp's
   * blocking execute would otherwise hold the job (and a clear right after it)
   * until the whole chapter downloaded.
   */
  @OptIn(InternalCoroutinesApi::class)
  private suspend fun executeCancellable(request: Request): Response {
    val call = httpClient.newCall(request)
    // Cancellation must abort the socket before this blocking coroutine can finish.
    // Keep the handler through response-body reads in the enclosing download job.
    val handle = coroutineContext[Job]!!.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { call.cancel() }
    try {
      return call.execute()
    } catch (e: Throwable) {
      handle.dispose()
      throw e
    }
  }

  private suspend fun requestFor(
    url: String,
    sourceHeaders: Map<String, String>,
  ): Request {
    val requestUrl = url.toHttpUrl()
    val builder = Request.Builder().url(requestUrl)
    // urls served by the configured server require the bearer token; third
    // party cdn links must not receive it
    val base = baseUrlStore.data.first()
    val token = tokenStore.data.first().trim()
    if (token.isNotEmpty() && requestUrl.hasSameOnlineOrigin(base)) {
      builder.header("Authorization", "Bearer $token")
    }
    // headers the source script asked for (Referer / User-Agent / Cookie for
    // hotlink protected cdns). Playback sends them too; without them a
    // chapter downloads fine while streaming and fails every single time.
    for ((name, value) in sourceHeaders) {
      builder.header(name, value)
    }
    return builder.build()
  }

  private fun isCertificateProblem(e: Throwable): Boolean = generateSequence(e) { it.cause }
    .take(8)
    .any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException }

  /**
   * A content type that says "this is a web page / api answer", never audio.
   * Unknown types stay allowed: plenty of cdns serve mp3 as
   * `application/octet-stream`, and rejecting those would break working
   * sources.
   */
  private fun isErrorContentType(contentType: MediaType?): Boolean {
    if (contentType == null) return false
    val type = contentType.type.lowercase()
    val subtype = contentType.subtype.lowercase()
    return type == "text" || "html" in subtype || "json" in subtype || "xml" in subtype
  }

  /** True when the first bytes of a body look like markup instead of audio. */
  private fun looksLikeText(
    buffer: ByteArray,
    length: Int,
  ): Boolean {
    for (index in 0 until minOf(length, TEXT_SNIFF_BYTES)) {
      val byte = buffer[index].toInt() and 0xFF
      when {
        // a utf-8 bom or leading whitespace is still html
        byte == 0xEF || byte == 0xBB || byte == 0xBF -> continue
        byte == 0x20 || byte == 0x09 || byte == 0x0A || byte == 0x0D -> continue
        byte == '<'.code || byte == '{'.code || byte == '['.code -> return true
        else -> return false
      }
    }
    return false
  }

  private companion object {
    val FULL_RANGE = Regex("bytes +0-([0-9]+)/([0-9]+)", RegexOption.IGNORE_CASE)

    /** Progress callbacks are throttled: five states a second is smooth. */
    private const val PROGRESS_INTERVAL_MS = 200L

    private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024

    private const val TEXT_SNIFF_BYTES = 8

    /** How much of a wrong answer (html/json page) is kept as the reason. */
    private const val BODY_PREVIEW_BYTES = 240
  }
}
