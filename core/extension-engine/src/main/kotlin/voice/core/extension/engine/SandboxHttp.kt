package voice.core.extension.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The http bridge source scripts use. Options and the response cross the JS
 * boundary as JSON strings:
 * options = `{params?, headers?, body?, json?, form?, timeoutMs?}`,
 * response = `{status, headers, setCookies, body}`. `setCookies` preserves
 * each original Set-Cookie value. The legacy scalar contains parsed cookie
 * pairs separated by semicolons; attributes remain in `setCookies`.
 */
public fun interface SandboxHttp {

  public suspend fun request(
    method: String,
    url: String,
    optionsJson: String,
  ): String
}

private const val MAX_RESPONSE_BYTES = 10L * 1024 * 1024
private const val DEFAULT_TIMEOUT_MS = 30_000L

public class OkHttpSandboxHttp(
  baseClient: OkHttpClient,
  /**
   * Shared cookie storage (typically backed by the host's WebView session).
   * Null disables cookies entirely, which is the behavior every source had
   * before login support existed.
   */
  private val jar: SourceCookieJar? = null,
) : SandboxHttp {

  private val baseClient = baseClient.newBuilder().build()

  override suspend fun request(
    method: String,
    url: String,
    optionsJson: String,
  ): String {
    val options: JsonObject = if (optionsJson.isBlank()) {
      JsonObject(emptyMap())
    } else {
      Json.parseToJsonElement(optionsJson).jsonObject
    }
    val timeoutMs = options["timeoutMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: DEFAULT_TIMEOUT_MS
    val httpUrl = url.toHttpUrl()
    val urlBuilder = httpUrl.newBuilder()
    options["params"]?.jsonObject?.forEach { (name, value) ->
      urlBuilder.addQueryParameter(name, value.jsonPrimitive.content)
    }
    val client = baseClient.newBuilder()
      .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
      .build()
    val builder = Request.Builder().url(urlBuilder.build())
    var explicitCookie = false
    options["headers"]?.jsonObject?.forEach { (name, value) ->
      if (name.equals("Cookie", ignoreCase = true)) explicitCookie = true
      builder.header(name, value.jsonPrimitive.content)
    }
    // A cookie the script sets itself wins: sources written before login
    // support assembled their own Cookie header and must keep working.
    if (!explicitCookie) {
      val cookie = jar?.get(urlBuilder.build().toString()).orEmpty()
      if (cookie.isNotBlank()) builder.header("Cookie", cookie)
    }
    val body = when {
      options["json"] != null -> {
        options["json"].toString()
          .toRequestBody("application/json; charset=utf-8".toMediaType())
      }
      options["form"] != null -> {
        val form = FormBody.Builder()
        options["form"]?.jsonObject?.forEach { (name, value) ->
          form.add(name, value.jsonPrimitive.content)
        }
        form.build()
      }
      options["body"] != null -> {
        val contentType = options["headers"]?.jsonObject?.entries
          ?.lastOrNull { (name, _) -> name.equals("Content-Type", ignoreCase = true) }
          ?.value?.jsonPrimitive?.content ?: "application/octet-stream"
        options["body"]?.jsonPrimitive?.content
          ?.toRequestBody(contentType.toMediaType())
      }
      method.equals("POST", ignoreCase = true) -> ByteArray(0).toRequestBody(null)
      else -> null
    }
    builder.method(method.uppercase(), body)
    val call = client.newCall(builder.build())
    // enqueue + invokeOnCancellation: when the caller's coroutine is cancelled
    // (e.g. the user switches recommendation slots) the socket must be aborted
    // too. `execute()` could not be cancelled, so abandoned calls kept their
    // connections open for the whole callTimeout and starved the NAT.
    val response = suspendCancellableCoroutine<Response> { continuation ->
      continuation.invokeOnCancellation { call.cancel() }
      call.enqueue(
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
    return try {
      withContext(Dispatchers.IO) {
        response.use { response ->
          val source = response.body.source()
          source.request(MAX_RESPONSE_BYTES + 1)
          check(source.buffer.size <= MAX_RESPONSE_BYTES) { "响应超过 ${MAX_RESPONSE_BYTES / 1024 / 1024}MB 上限: $url" }
          val text = source.readUtf8()
          val setCookies = response.headers.values("Set-Cookie")
          if (jar != null && setCookies.isNotEmpty()) {
            // Persist before the response is closed so the next request of the
            // same source sees session cookies the site just rotated. A broker
            // that cannot store one header must never fail the whole request.
            try {
              jar.store(response.request.url.toString(), setCookies)
            } catch (_: Exception) {
              // A broker that cannot store one header must never fail the
              // whole request.
            }
          }
          val headers = buildJsonObject {
            val merged = LinkedHashMap<String, String>()
            response.headers.forEach { (name, value) ->
              val key = name.lowercase()
              if (key != "set-cookie") {
                merged[key] = merged[key]?.let { "$it, $value" } ?: value
              }
            }
            if (setCookies.isNotEmpty()) {
              merged["set-cookie"] = setCookies.mapNotNull { value ->
                okhttp3.Cookie.parse(response.request.url, value)?.let { "${it.name}=${it.value}" }
              }.joinToString("; ")
            }
            merged.forEach { (name, value) -> put(name, value) }
          }
          buildJsonObject {
            put("status", response.code)
            put("headers", headers)
            put("setCookies", JsonArray(setCookies.map { JsonPrimitive(it) }))
            put("body", text)
          }.toString()
        }
      }
    } catch (e: Throwable) {
      // Cancelled between enqueue and the IO hop: release the body instead of
      // leaking the connection.
      response.close()
      throw e
    }
  }
}
