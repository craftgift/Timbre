package voice.core.tianyi

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import voice.core.cloudDrive.CloudDriveAuthenticationException
import voice.core.cloudDrive.CloudDriveEntry
import voice.core.cloudDrive.CloudDriveHttpClient
import voice.core.cloudDrive.CloudDriveListing
import voice.core.cloudDrive.CloudDriveLoginResult
import voice.core.cloudDrive.CloudDriveProvider
import voice.core.cloudDrive.CloudDriveRequestException
import voice.core.cloudDrive.CloudDriveStream
import voice.core.cloudDrive.CloudDriveWebAuth
import voice.core.logging.api.Logger
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import voice.core.strings.R as StringsR

@ContributesIntoSet(AppScope::class)
public class TianyiDriveProvider internal constructor(
  client: OkHttpClient,
  private val baseUrl: HttpUrl,
  private val apiBaseUrl: HttpUrl = baseUrl,
  private val trustedUrlCheck: (HttpUrl) -> Boolean = ::isTrustedDownloadUrl,
) : CloudDriveProvider {
  @Inject
  public constructor(@CloudDriveHttpClient client: OkHttpClient) : this(
    client = client,
    baseUrl = "https://cloud.189.cn/".toHttpUrl(),
    apiBaseUrl = "https://api.cloud.189.cn/".toHttpUrl(),
  )

  private val tokenMutex = Mutex()

  @Volatile
  private var cachedToken: AccessTokenCache? = null

  private val client = client.newBuilder()
    .followRedirects(false)
    .followSslRedirects(false)
    .connectTimeout(15, TimeUnit.SECONDS)
    .readTimeout(30, TimeUnit.SECONDS)
    .callTimeout(45, TimeUnit.SECONDS)
    .build()

  public override val id: String = "tianyi"
  public override val loginUrl: String =
    "https://cloud.189.cn/api/portal/loginUrl.action?redirectURL=https://cloud.189.cn/web/main"
  public override val userAgent: String =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
  public override val rootFolderId: String = ROOT_ID
  public override val displayNameRes: Int = StringsR.string.cloud_drive_tianyi
  public override val webAuth: CloudDriveWebAuth = CloudDriveWebAuth(
    allowedDomains = listOf("189.cn", "21cn.com", "dlife.cn"),
    cookieOrigins = listOf(
      "https://189.cn",
      "https://open.e.189.cn",
      "https://m.cloud.189.cn",
      "https://h5.cloud.189.cn",
      "https://cloud.189.cn",
    ),
    clearOrigins = listOf(
      "https://cloud.189.cn",
      "https://h5.cloud.189.cn",
      "https://m.cloud.189.cn",
      "https://open.e.189.cn",
      "https://e.189.cn",
      "https://189.cn",
    ),
  )

  public override suspend fun login(cookie: String): CloudDriveLoginResult {
    val session = Session(cookie)
    val info = requestJson(api("api/open/user/getUserInfoForPortal.action"), session)
    val accountId = info.idText("userId")
      ?: info.text("account")
      ?: info.text("loginName")
      ?: throw CloudDriveAuthenticationException()
    val name = info.text("nickName") ?: info.text("loginName") ?: accountId
    probe(session)
    return CloudDriveLoginResult(accountId, name, session.cookie())
  }

  /** Cheapest call that proves the file listing endpoint accepts the cookie. */
  private suspend fun probe(session: Session) {
    val response = requestJson(personalListUrl(PERSONAL_ROOT_ID, pageNum = 1, pageSize = 1), session)
    if (response["fileListAO"] !is JsonObject) invalid("probe missing fileListAO")
  }

  public override suspend fun list(
    cookie: String,
    folderId: String,
  ): CloudDriveListing {
    val session = Session(cookie)
    val entries = when {
      folderId == ROOT_ID -> listRootSpaces(session)
      folderId.startsWith(FAMILY_PREFIX) -> listFamilyFolder(session, folderId)
      isSafeEntryId(folderId) -> listPersonalFolder(session, folderId)
      else -> invalid("invalid folderId")
    }
    return CloudDriveListing(entries, session.refreshed())
  }

  private suspend fun listRootSpaces(session: Session): List<CloudDriveEntry> {
    val spaces = mutableListOf(
      CloudDriveEntry(id = PERSONAL_ROOT_ID, name = "个人文件", isDirectory = true),
    )
    val families = requestFamilyJson(familyApi("open/family/manage/getFamilyList.action"), session)
    val list = families.optionalArray("familyInfoResp")
    for ((index, item) in list.withIndex()) {
      val family = item as? JsonObject ?: continue
      val familyId = family.idText("familyId")?.takeIf(::isSafeEntryId) ?: continue
      val remark = family.text("remarkName")
      val name = when {
        remark != null -> "家庭共享（$remark）"
        list.size > 1 -> "家庭共享 ${index + 1}"
        else -> "家庭共享"
      }
      spaces += CloudDriveEntry(id = "$FAMILY_PREFIX$familyId", name = name, isDirectory = true)
    }
    return spaces
  }

  private suspend fun listPersonalFolder(
    session: Session,
    folderId: String,
  ): List<CloudDriveEntry> = listPaged(
    session = session,
    buildUrl = { page -> personalListUrl(folderId, page, PAGE_SIZE) },
    entryId = { it },
  )

  private suspend fun listFamilyFolder(
    session: Session,
    encodedId: String,
  ): List<CloudDriveEntry> {
    val rest = encodedId.removePrefix(FAMILY_PREFIX)
    val familyId = rest.substringBefore(':').takeIf(::isSafeEntryId) ?: invalid("invalid familyId")
    val folderId = if (':' in rest) {
      rest.substringAfter(':').takeIf(::isSafeEntryId) ?: invalid("invalid family folderId")
    } else {
      FAMILY_ROOT_ID
    }
    return listPaged(
      session = session,
      buildUrl = { page -> familyListUrl(familyId, folderId, page, PAGE_SIZE) },
      entryId = { "$FAMILY_PREFIX$familyId:$it" },
      fetch = { url -> requestFamilyJson(url, session) },
    )
  }

  private suspend fun listPaged(
    session: Session,
    buildUrl: (Int) -> HttpUrl,
    entryId: (String) -> String,
    fetch: suspend (HttpUrl) -> JsonObject = { url -> requestJson(url, session) },
  ): List<CloudDriveEntry> {
    val entries = linkedMapOf<String, CloudDriveEntry>()
    var expectedTotal: Long? = null
    for (page in 1..MAX_PAGES) {
      val response = fetch(buildUrl(page))
      val fileListAo = response["fileListAO"] as? JsonObject ?: invalid("missing fileListAO")
      val folders = fileListAo.optionalArray("folderList")
      val files = fileListAo.optionalArray("fileList")
      for (item in folders) {
        val folder = item as? JsonObject ?: invalid("invalid folder element")
        val rawId = folder.idText("id")?.takeIf(::isSafeEntryId) ?: invalid("invalid folder id")
        val name = folder.text("name") ?: invalid("missing folder name")
        val modifiedAt = folder.parseTimeMillis("lastOpTime", "createDate")
        val entry = CloudDriveEntry(id = entryId(rawId), name = name, isDirectory = true, size = 0L, modifiedAt = modifiedAt)
        if (entries.put(entry.id, entry) != null) invalid("duplicate folder id")
      }
      for (item in files) {
        val file = item as? JsonObject ?: invalid("invalid file element")
        val rawId = file.idText("id")?.takeIf(::isSafeEntryId) ?: invalid("invalid file id")
        val name = file.text("name") ?: invalid("missing file name")
        val size = file.optionalNumber("size")
        val modifiedAt = file.parseTimeMillis("lastOpTime", "createDate")
        val entry = CloudDriveEntry(id = entryId(rawId), name = name, isDirectory = false, size = size, modifiedAt = modifiedAt)
        if (entries.put(entry.id, entry) != null) invalid("duplicate file id")
      }
      val pageItems = folders.size + files.size
      // The advertised total decides when the listing is complete. A short page
      // alone only means "last page" when the response carries no total: with a
      // total, a server that returns fewer entries than it announced would
      // otherwise turn an incomplete listing into a silently successful one.
      val advertisedTotal = (fileListAo["count"] as? JsonPrimitive)?.longOrNull?.takeIf { it >= 0 }
      if (advertisedTotal != null) {
        if (expectedTotal != null && advertisedTotal != expectedTotal) invalid("listing total changed")
        expectedTotal = advertisedTotal
      }
      // Some directory-only responses report zero despite listing folders.
      val complete = expectedTotal?.let { entries.size >= it } ?: (pageItems < PAGE_SIZE)
      if (complete) return entries.values.toList()
      if (pageItems == 0) invalid("incomplete listing")
    }
    invalid("exceeded max pages")
  }

  public override suspend fun resolve(
    cookie: String,
    fileId: String,
  ): CloudDriveStream {
    val session = Session(cookie)
    val response = if (fileId.startsWith(FAMILY_PREFIX)) {
      val rest = fileId.removePrefix(FAMILY_PREFIX)
      val familyId = rest.substringBefore(':').takeIf(::isSafeEntryId) ?: invalid("invalid familyId")
      val realFileId = rest.substringAfter(':', "").takeIf(::isSafeEntryId) ?: invalid("invalid family fileId")
      val url = familyApi("open/family/file/getFileDownloadUrl.action").newBuilder()
        .addQueryParameter("familyId", familyId)
        .addQueryParameter("fileId", realFileId)
        .build()
      requestFamilyJson(url, session)
    } else {
      if (!isSafeEntryId(fileId)) invalid("invalid fileId")
      val url = api("api/open/file/getFileDownloadUrl.action").newBuilder()
        .addQueryParameter("fileId", fileId)
        .build()
      requestJson(url, session)
    }
    val rawUrl = response.text("fileDownloadUrl") ?: invalid("missing fileDownloadUrl")
    val candidate = normalizeDownloadUrl(rawUrl) ?: invalid("malformed fileDownloadUrl")
    if (!trustedUrlCheck(candidate)) {
      Logger.w("Tianyi resolve untrusted candidate host=${candidate.host} scheme=${candidate.scheme} port=${candidate.port}")
      throw CloudDriveRequestException("Untrusted Tianyi download destination", false)
    }
    val finalUrl = resolveFinalDownloadUrl(session, candidate)
    return CloudDriveStream(
      url = finalUrl.toString(),
      headers = mapOf(
        "Cookie" to session.cookie(),
        "Referer" to PORTAL_REFERER,
        "User-Agent" to userAgent,
      ),
      refreshedCookie = session.refreshed(),
    )
  }

  private suspend fun resolveFinalDownloadUrl(
    session: Session,
    start: HttpUrl,
  ): HttpUrl {
    var current = start
    repeat(MAX_REDIRECTS + 1) { hop ->
      val request = Request.Builder()
        .url(current)
        .header("Cookie", session.cookie())
        .header("Referer", PORTAL_REFERER)
        .header("User-Agent", userAgent)
        .header("Range", "bytes=0-0")
        .get()
        .build()
      val next = executeCall(request) { response ->
        if (response.code in REDIRECT_CODES) {
          val location = response.header("Location") ?: invalid("missing redirect Location")
          val resolved = normalizeDownloadUrl(location, base = current) ?: invalid("invalid redirect Location")
          if (!trustedUrlCheck(resolved)) {
            Logger.w("Tianyi resolve untrusted redirect host=${resolved.host} scheme=${resolved.scheme} port=${resolved.port}")
            throw CloudDriveRequestException("Untrusted Tianyi download destination", false)
          }
          session.merge(response)
          resolved
        } else {
          when {
            response.code == 401 -> throw CloudDriveAuthenticationException()
            response.code == 403 -> throw classifyErrorResponse(
              response,
              defaultMessage = "Tianyi download access denied",
              retryable = false,
            )
            response.code == 429 -> throw CloudDriveRequestException("Tianyi download HTTP error 429", false)
            response.code == 200 || response.code == 206 || response.code == 416 -> {
              session.merge(response)
              null
            }
            else -> throw CloudDriveRequestException(
              "Tianyi download HTTP error ${response.code}",
              response.code == 408 || response.code in 500..599,
            )
          }
        }
      }
      if (next == null) return current
      if (hop == MAX_REDIRECTS) throw CloudDriveRequestException("Too many Tianyi download redirects", false)
      current = next
    }
    throw CloudDriveRequestException("Too many Tianyi download redirects", false)
  }

  private fun personalListUrl(
    folderId: String,
    pageNum: Int,
    pageSize: Int,
  ): HttpUrl = api("api/open/file/listFiles.action").newBuilder()
    .addQueryParameter("folderId", folderId)
    .addQueryParameter("pageNum", pageNum.toString())
    .addQueryParameter("pageSize", pageSize.toString())
    .addQueryParameter("mediaType", "0")
    .addQueryParameter("iconOption", "5")
    .addQueryParameter("orderBy", "lastOpTime")
    .addQueryParameter("descending", "false")
    .build()

  private fun familyListUrl(
    familyId: String,
    folderId: String,
    pageNum: Int,
    pageSize: Int,
  ): HttpUrl = familyApi("open/family/file/listFiles.action").newBuilder()
    .addQueryParameter("familyId", familyId)
    .addQueryParameter("folderId", folderId)
    .addQueryParameter("pageNum", pageNum.toString())
    .addQueryParameter("pageSize", pageSize.toString())
    .addQueryParameter("mediaType", "0")
    .addQueryParameter("iconOption", "5")
    .addQueryParameter("orderBy", "3")
    .addQueryParameter("descending", "false")
    .build()

  private fun api(path: String): HttpUrl = baseUrl.resolve(path) ?: invalid("invalid api path")
  private fun familyApi(path: String): HttpUrl = apiBaseUrl.resolve(path) ?: invalid("invalid family api path")

  private suspend fun requestJson(
    url: HttpUrl,
    session: Session,
  ): JsonObject {
    val request = Request.Builder()
      .url(url)
      .header("Cookie", session.cookie())
      .header("Referer", PORTAL_REFERER)
      .header("User-Agent", userAgent)
      .header("Accept", "application/json;charset=UTF-8")
      .build()
    return executeJson(request, session)
  }

  private suspend fun requestFamilyJson(
    url: HttpUrl,
    session: Session,
  ): JsonObject {
    repeat(2) { attempt ->
      val accessToken = getAccessToken(session, forceRefresh = attempt > 0)
      val timestamp = System.currentTimeMillis().toString()
      val signParams = linkedMapOf<String, String>()
      for (i in 0 until url.querySize) {
        signParams[url.queryParameterName(i)] = url.queryParameterValue(i).orEmpty()
      }
      signParams["Timestamp"] = timestamp
      signParams["AccessToken"] = accessToken
      val request = Request.Builder()
        .url(url)
        .header("Sign-Type", SIGN_TYPE_MD5)
        .header("Timestamp", timestamp)
        .header("Accesstoken", accessToken)
        .header("Signature", md5Signature(signParams))
        .header("Referer", PORTAL_REFERER)
        .header("User-Agent", userAgent)
        .header("Accept", "application/json;charset=UTF-8")
        .build()
      try {
        return executeJson(request, session = null)
      } catch (error: CloudDriveAuthenticationException) {
        cachedToken = null
        if (attempt == 1) throw error
      }
    }
    throw CloudDriveAuthenticationException()
  }

  private suspend fun getAccessToken(
    session: Session,
    forceRefresh: Boolean = false,
  ): String {
    val cacheKey = session.authCacheKey()
    if (!forceRefresh) {
      cachedToken?.takeIf {
        it.cacheKey == cacheKey && System.currentTimeMillis() < it.expiresAtMillis - TOKEN_REFRESH_BUFFER_MS
      }?.let { return it.accessToken }
    }
    return tokenMutex.withLock {
      if (!forceRefresh) {
        cachedToken?.takeIf {
          it.cacheKey == cacheKey && System.currentTimeMillis() < it.expiresAtMillis - TOKEN_REFRESH_BUFFER_MS
        }?.let { return@withLock it.accessToken }
      }
      val brief = requestJson(api("api/portal/v2/getUserBriefInfo.action"), session)
      val sessionKey = brief.text("sessionKey") ?: throw CloudDriveAuthenticationException()
      val tokenUrl = api("api/open/oauth2/getAccessTokenBySsKey.action").newBuilder()
        .addQueryParameter("sessionKey", sessionKey)
        .build()
      val timestamp = System.currentTimeMillis().toString()
      val tokenReq = Request.Builder()
        .url(tokenUrl)
        .header("Cookie", session.cookie())
        .header("Sign-Type", SIGN_TYPE_MD5)
        .header("Timestamp", timestamp)
        .header("AppKey", WEB_APP_KEY)
        .header("Signature", md5Signature(mapOf("Timestamp" to timestamp, "AppKey" to WEB_APP_KEY)))
        .header("Referer", PORTAL_REFERER)
        .header("User-Agent", userAgent)
        .header("Accept", "application/json;charset=UTF-8")
        .build()
      val tokenResp = executeJson(tokenReq, session)
      val accessToken = tokenResp.text("accessToken") ?: throw CloudDriveAuthenticationException()
      val expiresInSec = tokenResp.number("expiresIn")?.takeIf { it > 0L } ?: DEFAULT_TOKEN_TTL_SEC
      val expiresAtMillis = System.currentTimeMillis() + expiresInSec * 1_000L
      cachedToken = AccessTokenCache(cacheKey = cacheKey, accessToken = accessToken, expiresAtMillis = expiresAtMillis)
      accessToken
    }
  }

  private suspend fun executeJson(
    request: Request,
    session: Session?,
  ): JsonObject = executeCall(request) { response ->
    if (response.code == 401 || response.code == 403) throw CloudDriveAuthenticationException()
    if (!response.isSuccessful) {
      throw classifyErrorResponse(
        response,
        defaultMessage = "Tianyi HTTP error ${response.code}",
        retryable = response.code == 408 || response.code in 500..599,
      )
    }
    val source = response.body.source()
    if (source.request(MAX_RESPONSE_BYTES + 1)) invalid("response too large")
    val bytes = source.readByteArray()
    val json = try {
      Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject ?: invalid("non-object json")
    } catch (_: IllegalArgumentException) {
      invalid("malformed json")
    }
    validateJson(json)
    session?.merge(response)
    json
  }

  private fun classifyErrorResponse(
    response: Response,
    defaultMessage: String,
    retryable: Boolean,
  ): IOException {
    val source = response.body.source()
    if (!source.request(MAX_ERROR_BYTES + 1)) {
      val text = source.readByteArray().decodeToString()
      val json = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
      if (json != null) {
        val errorCode = json.text("errorCode")
        val resCode = json.number("res_code")
        if (errorCode in AUTH_ERROR_CODES || resCode in AUTH_RES_CODES) {
          Logger.w("Tianyi HTTP ${response.code} auth error code=${errorCode ?: resCode}")
          return CloudDriveAuthenticationException()
        }
        if (errorCode != null || resCode != null) {
          Logger.w("Tianyi HTTP ${response.code} request error code=${errorCode ?: resCode}")
          return CloudDriveRequestException("Tianyi error ${errorCode ?: resCode}", false)
        }
      }
    }
    Logger.w("Tianyi HTTP ${response.code} path=${response.request.url.encodedPath}")
    return CloudDriveRequestException(defaultMessage, retryable)
  }

  private fun validateJson(json: JsonObject) {
    val errorCode = json.text("errorCode")
    if (errorCode != null) {
      if (errorCode in AUTH_ERROR_CODES) {
        Logger.w("Tianyi JSON auth errorCode=$errorCode")
        throw CloudDriveAuthenticationException()
      }
      Logger.w("Tianyi JSON request errorCode=$errorCode")
      throw CloudDriveRequestException("Tianyi error $errorCode", false)
    }
    val resCode = if ("res_code" in json && json["res_code"] !is JsonNull) json.number("res_code") ?: invalid("invalid res_code") else null
    if (resCode != null && resCode != 0L) {
      if (resCode in AUTH_RES_CODES) {
        Logger.w("Tianyi JSON auth res_code=$resCode")
        throw CloudDriveAuthenticationException()
      }
      Logger.w("Tianyi JSON request res_code=$resCode")
      throw CloudDriveRequestException("Tianyi error $resCode", false)
    }
  }

  private suspend fun <T> executeCall(
    request: Request,
    handle: (Response) -> T,
  ): T = suspendCancellableCoroutine { continuation ->
    val call = client.newCall(request)
    continuation.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
      override fun onFailure(
        call: Call,
        e: IOException,
      ) {
        Logger.w("Tianyi request failed host=${request.url.host} type=${e.javaClass.simpleName}")
        continuation.resumeWithException(CloudDriveRequestException("Tianyi request failed", true))
      }

      override fun onResponse(
        call: Call,
        response: Response,
      ) {
        try {
          val result = response.use(handle)
          continuation.resume(result)
        } catch (error: IOException) {
          continuation.resumeWithException(
            if (error is CloudDriveAuthenticationException || error is CloudDriveRequestException) {
              error
            } else {
              Logger.w("Tianyi response read failed type=${error.javaClass.simpleName}")
              CloudDriveRequestException("Tianyi request or response failed", true)
            },
          )
        }
      }
    })
  }

  private class Session(original: String) {
    val values = linkedMapOf<String, String>()
    private var changed = false

    init {
      if (original.isBlank() || original.any { it.code < 32 || it.code >= 127 }) throw CloudDriveAuthenticationException()
      original.split(';').filter { it.isNotBlank() }.forEach { part ->
        val pair = part.trim().split('=', limit = 2)
        if (pair.size != 2 || !COOKIE_NAME.matches(pair[0])) throw CloudDriveAuthenticationException()
        values[pair[0]] = pair[1]
      }
      if (values.isEmpty()) throw CloudDriveAuthenticationException()
    }

    fun cookie(): String = values.entries.joinToString("; ") { "${it.key}=${it.value}" }
    fun refreshed(): String? = if (changed) cookie() else null
    fun authCacheKey(): String = values["COOKIE_LOGIN_USER"] ?: cookie()

    fun merge(response: Response) {
      for (header in response.headers.values("Set-Cookie")) {
        val parsed = Cookie.parse(response.request.url, header) ?: continue
        if (parsed.expiresAt <= System.currentTimeMillis()) {
          if (values.remove(parsed.name) != null) changed = true
        } else if (values.put(parsed.name, parsed.value) != parsed.value) {
          changed = true
        }
      }
    }
  }

  private data class AccessTokenCache(
    val cacheKey: String,
    val accessToken: String,
    val expiresAtMillis: Long,
  )

  internal companion object {
    const val ROOT_ID: String = "root"
    const val PERSONAL_ROOT_ID: String = "-11"
    private const val FAMILY_ROOT_ID: String = ""
    private const val FAMILY_PREFIX: String = "family:"
    private const val WEB_APP_KEY: String = "600100422"
    private const val SIGN_TYPE_MD5: String = "1"
    private const val DEFAULT_TOKEN_TTL_SEC: Long = 3_600L
    private const val TOKEN_REFRESH_BUFFER_MS: Long = 60_000L
    private const val PORTAL_REFERER = "https://cloud.189.cn/"
    private const val PAGE_SIZE = 100
    private const val MAX_PAGES = 10_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024
    private const val MAX_ERROR_BYTES = 64L * 1024
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val AUTH_ERROR_CODES = setOf(
      "InvalidSessionKey",
      "InvalidAccessToken",
      "UserInvalidOpenToken",
      "InfoSecurityError",
      "InvalidSignature",
      "UserNotLogin",
    )
    private val AUTH_RES_CODES = setOf(-1L)

    /**
     * Download links redirect to the provincial Telecom CDN that stores the file, and every province runs its own
     * domain (tjtele.com for Tianjin, telecomjs.com for Jiangsu, ctyunxs.cn for the shared cloud CDN, ...). Listing
     * them one by one means any file placed on a province nobody listed yet fails to play, so the rule matches the
     * known domain families instead. A host qualifies only when it equals or is a subdomain of one of these.
     */
    private val TRUSTED_DOMAIN_SUFFIXES = listOf(
      "189.cn",
      "ctyunxs.cn",
      "ctyun.cn",
      "ctcdn.cn",
      "chinatelecom.cn",
      "telecomjs.com",
      "tjtele.com",
    )

    /**
     * Provincial Telecom CDN domains are a province abbreviation glued to "telecom"/"tele": tjtele.com (Tianjin),
     * sxtele.com (Shanxi), telecomjs.com (Jiangsu), hbtele.cn (Hubei). The abbreviation is exactly two letters, so
     * the pattern pins it to two: a looser "[a-z]{2,}tele" also matched invented hosts such as "eviltjtele.com",
     * which would have widened the allow-list to any such name.
     */
    private val PROVINCIAL_CDN_PATTERN = Regex("^(?:telecom[a-z]{2}|[a-z]{2}tele)\\.(?:com|cn)$")

    /** True when [host] is a provincial Telecom CDN family the pattern above describes. */
    private fun isProvincialCdnHost(host: String): Boolean {
      if (PROVINCIAL_CDN_PATTERN.matches(host)) return true
      // A CDN node usually puts a location label in front of the provincial domain, as in
      // "qd-gzgafy-tj-home.tjtele.com"; the suffix is what identifies the operator.
      val labels = host.split('.')
      return labels.size >= 3 && PROVINCIAL_CDN_PATTERN.matches(labels.takeLast(2).joinToString("."))
    }

    private val COOKIE_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
    private val ENTRY_ID_PATTERN = Regex("[A-Za-z0-9_-]+")
    private val DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private val CHINA_OFFSET = ZoneOffset.ofHours(8)

    fun isTrustedDownloadUrl(url: HttpUrl): Boolean = url.isHttps &&
      url.username.isEmpty() &&
      url.password.isEmpty() &&
      url.port == 443 &&
      (
        TRUSTED_DOMAIN_SUFFIXES.any { url.host == it || url.host.endsWith(".$it") } ||
          isProvincialCdnHost(url.host)
        )

    internal fun normalizeDownloadUrl(
      raw: String,
      base: HttpUrl? = null,
    ): HttpUrl? {
      val cleaned = raw.trim().replace("&amp;", "&").let {
        if (it.startsWith("//")) "https:$it" else it
      }
      val parsed = (base?.resolve(cleaned) ?: cleaned.toHttpUrlOrNull()) ?: return null
      return if (parsed.scheme == "http" && parsed.port == 80) {
        parsed.newBuilder().scheme("https").port(443).build()
      } else {
        parsed
      }
    }

    private fun md5Signature(params: Map<String, String>): String {
      val canonical = params.entries
        .map { "${it.key}=${it.value}" }
        .sorted()
        .joinToString("&")
      val digest = MessageDigest.getInstance("MD5").digest(canonical.toByteArray(Charsets.UTF_8))
      return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isSafeEntryId(value: String): Boolean = ENTRY_ID_PATTERN.matches(value)
    private fun invalid(reason: String): Nothing {
      Logger.w("Tianyi invalid response: $reason")
      throw CloudDriveRequestException("Invalid Tianyi response", false)
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    private fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull
    private fun JsonObject.idText(key: String): String? = (get(key) as? JsonPrimitive)
      ?.takeIf { it.isString || it.longOrNull != null }
      ?.contentOrNull
      ?.takeIf { it.isNotBlank() }

    private fun JsonObject.optionalArray(key: String): JsonArray {
      val element = get(key)
      if (element == null || element is JsonNull) return JsonArray(emptyList())
      return element as? JsonArray ?: invalid("invalid array $key")
    }

    private fun JsonObject.optionalNumber(key: String): Long {
      val element = get(key)
      if (element == null || element is JsonNull) return 0L
      val value = (element as? JsonPrimitive)?.longOrNull ?: invalid("invalid number $key")
      if (value < 0) invalid("negative $key")
      return value
    }

    private fun JsonObject.parseTimeMillis(vararg keys: String): Long {
      for (key in keys) {
        val primitive = get(key) as? JsonPrimitive ?: continue
        primitive.longOrNull?.let { num ->
          if (num < 0) return 0L
          return if (num < 1_000_000_000_000L) num * 1_000L else num
        }
        val text = primitive.contentOrNull?.trim().orEmpty()
        if (text.isEmpty()) continue
        runCatching { LocalDateTime.parse(text, DATE_FORMATTER).toInstant(CHINA_OFFSET).toEpochMilli() }
          .getOrNull()
          ?.let { return it }
        runCatching { Instant.parse(text).toEpochMilli() }
          .getOrNull()
          ?.let { return it }
      }
      return 0L
    }
  }
}
