package voice.core.tianyi

import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import voice.core.cloudDrive.CloudDriveRequestException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class TianyiDriveListingRegressionTest {
  private lateinit var server: MockWebServer
  private lateinit var client: OkHttpClient
  private lateinit var provider: TianyiDriveProvider
  private var firstPage = emptyPage()
  private var secondPage = emptyPage()
  private val familyStatus = AtomicInteger(200)

  @Before
  fun setUp() {
    server = MockWebServer()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
        "/api/open/file/listFiles.action" -> json(
          when (request.url.queryParameter("pageNum")) {
            "1" -> firstPage
            "2" -> secondPage
            else -> emptyPage(count = 101)
          },
        )
        "/api/portal/v2/getUserBriefInfo.action" -> json("""{"sessionKey":"validation-session"}""")
        "/api/open/oauth2/getAccessTokenBySsKey.action" -> json("""{"accessToken":"validation-token","expiresIn":3600}""")
        "/open/family/manage/getFamilyList.action" -> MockResponse.Builder()
          .code(familyStatus.get())
          .body(if (familyStatus.get() == 200) """{"res_code":0,"familyInfoResp":[]}""" else "controlled failure")
          .build()
        else -> MockResponse.Builder().code(404).build()
      }
    }
    server.start()
    client = OkHttpClient()
    provider = TianyiDriveProvider(client, server.url("/"))
  }

  @After
  fun tearDown() {
    server.close()
    client.connectionPool.evictAll()
    client.dispatcher.executorService.shutdown()
  }

  @Test
  fun folderArrayTypeChangeCannotBecomeSuccessfulEmptyListing() = runBlocking<Unit> {
    firstPage = """{"res_code":0,"fileListAO":{"count":1,"folderList":{},"fileList":[]}}"""

    val failure = assertFailsWith<CloudDriveRequestException> {
      provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID)
    }
    assertFalse(failure.retryable)
  }

  @Test
  fun fileArrayTypeChangeCannotBecomeSuccessfulEmptyListing() = runBlocking<Unit> {
    firstPage = """{"res_code":0,"fileListAO":{"count":1,"folderList":[],"fileList":"broken"}}"""

    val failure = assertFailsWith<CloudDriveRequestException> {
      provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID)
    }
    assertFalse(failure.retryable)
  }

  @Test
  fun shortPageCannotSilentlyCompleteAnAdvertisedLargerListing() = runBlocking<Unit> {
    // Positive control first: the same fixture encoding, endpoint, paging parameters and entry shape with a
    // full first page and the same advertised total must produce the complete listing. Once this passes, a
    // later rejection of the short page cannot be blamed on the fixture, the URL, the parameters or an id.
    firstPage = page((1..100).map(::file), count = 101)
    secondPage = page(listOf(file(101)), count = 101)
    val complete = provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID)
    assertEquals(101, complete.entries.size, "A full first page plus the remaining entry must be listed completely")

    // Probe: only the first-page length changes, while the response still advertises the same total.
    firstPage = page(listOf(file(1)), count = 101)
    secondPage = page((2..101).map(::file), count = 101)

    // Exactly one of the two outcomes may hold: the completed listing, or an explicit rejection of the short
    // page. A bare non-retryable failure is no longer accepted as "explicit rejection".
    try {
      val listing = provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID)
      assertEquals(101, listing.entries.size, "The supplied total requires completion or explicit rejection, not one successful entry")
    } catch (failure: CloudDriveRequestException) {
      assertFalse(failure.retryable, "An explicit rejection of an incomplete listing must not be retryable")
      // Pinned to the provider's own response-validation rejection, so transport, auth, HTTP-status and
      // res_code failures cannot satisfy this probe. Residual uncertainty is stated below.
      assertEquals(
        "Invalid Tianyi response",
        failure.message,
        "The short page must be rejected by response validation, not by an unrelated failure",
      )
    }
    // Still unproven without the real vendor contract: that the implementation actually reads the advertised
    // total (rather than rejecting any page shorter than pageSize), and what the vendor's count field means.
    // This test only proves the controlled short page is not silently accepted as a complete listing.
  }

  @Test
  fun laterPageCannotDiscardOrChangeAnEarlierTotal() = runBlocking<Unit> {
    firstPage = page((1..100).map(::file), count = 101)
    for (response in listOf(emptyPage().replace("\"count\":0,", ""), emptyPage(), page(listOf(file(101)), 100))) {
      secondPage = response
      assertFailsWith<CloudDriveRequestException> {
        provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID)
      }
    }
    secondPage = page(listOf(file(101)), 101).replace("\"count\":101,", "")
    assertEquals(101, provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.PERSONAL_ROOT_ID).entries.size)
  }

  @Test
  fun familyServerFailureCannotBecomeSuccessfulPersonalOnlyRoot() = runBlocking<Unit> {
    familyStatus.set(503)

    val failure = assertFailsWith<CloudDriveRequestException> {
      provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.ROOT_ID)
    }
    assertEquals(true, failure.retryable)
  }

  @Test
  fun familyRateLimitCannotBecomeSuccessfulPersonalOnlyRoot() = runBlocking<Unit> {
    familyStatus.set(429)

    val failure = assertFailsWith<CloudDriveRequestException> {
      provider.list("COOKIE_LOGIN_USER=validation-only", TianyiDriveProvider.ROOT_ID)
    }
    assertFalse(failure.retryable)
  }

  private fun json(body: String): MockResponse = MockResponse.Builder().body(body).build()

  private fun file(id: Int): String = """{"id":"$id","name":"$id.mp3","size":42}"""

  private fun page(
    files: List<String>,
    count: Int,
  ): String = """{"res_code":0,"fileListAO":{"count":$count,"folderList":[],"fileList":[${files.joinToString(",")}]}}"""

  private fun emptyPage(count: Int = 0): String = page(emptyList(), count)
}
