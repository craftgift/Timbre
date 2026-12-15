package voice.app

import android.app.Application
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.ui.VoiceTheme
import voice.features.webdav.WebDavBrowseError
import voice.features.webdav.WebDavBrowseScreen
import voice.navigation.Origin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import voice.core.strings.R as StringsR

@RunWith(AndroidJUnit4::class)
class WebDavBrowseTimingRegressionDeviceTest {
  @Suppress("DEPRECATION")
  @get:Rule
  val compose = createComposeRule()
  private lateinit var context: Context
  private lateinit var fixture: WebDavBrowseTimingDeviceFixtures
  private val contentShown = mutableStateOf(true)
  private var screenShown = false

  @Before
  fun prepare() {
    val application: Application = ApplicationProvider.getApplicationContext()
    assertEquals(WEBDAV_TIMING_PACKAGE, application.packageName)
    context = application
    fixture = WebDavBrowseTimingDeviceFixtures.create(application)
    screenShown = true
    compose.setContent {
      if (contentShown.value) VoiceTheme { WebDavBrowseScreen(fixture.serverId, Origin.Default) }
    }
    awaitRequest(fixture.initialRoot)
    fixture.initialRoot.release()
    awaitLoads()
    assertRoot(current = false)
  }

  @After
  fun cleanup() {
    var uiUnmounted = false
    try {
      if (screenShown) {
        compose.runOnIdle { contentShown.value = false }
        compose.waitForIdle()
        uiUnmounted = true
      }
    } finally {
      if (::fixture.isInitialized) fixture.close(uiUnmounted = uiUnmounted)
    }
  }

  @Test
  fun ui05_cancelledOldChildSuccessCannotReplaceParentSuccess() {
    assertParentWins(oldFailure = false, parentAuthFailure = false)
  }

  @Test
  fun ui05_cancelledOldChildFailureCannotReplaceParentSuccess() {
    assertParentWins(oldFailure = true, parentAuthFailure = false)
  }

  @Test
  fun ui05_cancelledOldChildSuccessCannotReplaceParentAuthFailure() {
    assertParentWins(oldFailure = false, parentAuthFailure = true)
  }

  @Test
  fun ui05_cancelledOldChildFailureCannotReplaceParentAuthFailure() {
    assertParentWins(oldFailure = true, parentAuthFailure = true)
  }

  @Test
  fun ui05_lateActiveSuccessCannotReplaceParentSuccess() {
    assertActiveOldParentWins(oldFailure = false)
  }

  @Test
  fun ui05_lateActiveFailureCannotReplaceParentSuccess() {
    assertActiveOldParentWins(oldFailure = true)
  }

  @Test
  fun mappingLoadedFolderWritesOnlyShortcutWithoutListingDescendants() {
    enterSub()
    val requestsBefore = fixture.requestCount()
    assertTrue(fixture.mappings().isEmpty())
    val _ = compose.onNodeWithText(text(StringsR.string.webdav_map_folder)).assertIsEnabled().performClick()
    awaitLoads()
    val mapping = fixture.mappings().single()
    assertEquals(fixture.serverId, mapping.serverId)
    assertEquals(fixture.subUrl, mapping.url)
    assertEquals("sub", mapping.displayName)
    assertEquals(requestsBefore, fixture.requestCount(), "Mapping must not enumerate descendants or open audio")
    fixture.assertNetworkScope()
    fixture.record("mapping-shortcut-only", mapOf("mappingCount" to 1, "additionalRequests" to 0))
  }

  @Test
  fun startIsIdempotentAfterInitialRootLoad() {
    val requestsBefore = fixture.requestCount()
    compose.runOnIdle { fixture.model.start(fixture.subUrl) }
    awaitLoads()
    assertRoot(current = false)
    assertEquals(requestsBefore, fixture.requestCount())
  }

  @Test
  fun ui06_upAtConfiguredRootNeverRequestsOutsideCredentialScope() {
    val before = fixture.requestCount()
    assertEquals(1, before)
    assertTrue(fixture.rootPath.split('/').filter { it.isNotBlank() }.size >= 2, "Use a configured directory below the server root")
    repeat(3) { up() }
    awaitLoads()
    assertRoot(current = false)
    assertEquals(before, fixture.requestCount(), "At configured root, up must not start any listing")
    assertEquals(listOf(fixture.rootPath), fixture.requestPaths())
    fixture.assertNetworkScope()
    fixture.record(
      "WEBDAV-UI-06-root-boundary",
      mapOf(
        "upClicks" to 3,
        "requestsBefore" to before,
        "requestsAfter" to fixture.requestCount(),
        "outsideRootRequests" to 0,
      ),
    )
  }

  @Test
  fun control_browseChildThenParentReturnsToConfiguredRoot() {
    enterSub()
    fixture.invalidateOnlyThisServerListingCache()
    val parent = fixture.enqueue(fixture.rootPath, entries = fixture.rootEntries(current = true), hold = true)
    up()
    awaitRequest(parent)
    parent.release()
    awaitLoads()
    assertRoot(current = true)
    assertEquals(listOf(fixture.rootPath, fixture.subPath, fixture.rootPath), fixture.requestPaths())
    fixture.assertNetworkScope()
    fixture.record("control-child-parent", mapOf("parentRequests" to parent.requestCount.get(), "outsideRootRequests" to 0))
  }

  private fun assertParentWins(
    oldFailure: Boolean,
    parentAuthFailure: Boolean,
  ) {
    enterSub()
    val old = fixture.enqueue(
      fixture.slowPath,
      if (oldFailure) 500 else 207,
      entries = if (oldFailure) emptyList() else fixture.obsoleteEntries(),
      hold = true,
    )
    clickEntry("slow-child")
    awaitRequest(old)
    val oldJob = fixture.currentLoadJob()
    assertTrue(oldJob.isActive)
    assertFalse(oldJob.isCancelled)
    assertTrue(fixture.state().loading)
    assertEquals(fixture.slowUrl, fixture.state().path, "Loading exposes the requested folder for retry and parent navigation")
    fixture.invalidateOnlyThisServerListingCache()
    val parent = fixture.enqueue(
      fixture.subPath,
      if (parentAuthFailure) 403 else 207,
      entries = if (parentAuthFailure) emptyList() else fixture.subEntries(),
      hold = true,
    )
    // The actual up action calls production load(parent), which cancels A. No extra VM load is issued.
    up()
    awaitRequest(parent)
    val parentJob = fixture.currentLoadJob()
    assertTrue(parentJob !== oldJob)
    awaitJob(oldJob)
    assertTrue(oldJob.isCancelled, "This real network scenario exercises production active cancellation")
    assertFalse(old.released.count == 0L, "Do not release A before B has completed")
    parent.release()
    awaitJob(parentJob)
    assertFalse(parentJob.isCancelled)
    assertParentOutcome(parentAuthFailure)
    assertEquals(1L, old.dispatcherReturned.count, "A dispatcher must still be held after B completes")
    assertFalse(old.timedOut)
    // Release only the server dispatcher after B wins; the cancelled HTTP Call cannot deliver A into the VM.
    old.release()
    compose.waitUntil(10_000) { old.dispatcherReturned.count == 0L }
    compose.waitForIdle()
    assertFalse(old.timedOut)
    assertFalse(parent.timedOut)
    assertTrue(oldJob.isCompleted && oldJob.isCancelled)
    assertParentOutcome(parentAuthFailure)
    assertFalse(exists("obsolete"))
    assertFalse(fixture.state().entries.any { it.name == "obsolete" })
    assertEquals(listOf(fixture.rootPath, fixture.subPath, fixture.slowPath, fixture.subPath), fixture.requestPaths())
    assertEquals(1, old.requestCount.get())
    assertEquals(1, parent.requestCount.get())
    fixture.assertNetworkScope()
    fixture.record(
      "WEBDAV-UI-05-parent-${if (parentAuthFailure) "auth-failure" else "success"}-old-${if (oldFailure) "failure" else "success"}",
      mapOf(
        "oldJobCompleted" to oldJob.isCompleted,
        "oldJobCancelled" to oldJob.isCancelled,
        "oldPlannedStatus" to old.status,
        "parentStatus" to parent.status,
        "oldDispatcherReturned" to (old.dispatcherReturned.count == 0L),
        "deliveredStaleResultVerified" to false,
        "outsideRootRequests" to 0,
      ),
    )
  }

  private fun assertActiveOldParentWins(oldFailure: Boolean) {
    enterSub()
    val old = fixture.enqueue(
      fixture.slowPath,
      if (oldFailure) 500 else 207,
      entries = if (oldFailure) emptyList() else fixture.obsoleteEntries(),
      hold = true,
    )
    try {
      clickEntry("slow-child")
      awaitRequest(old)
      val oldJob = fixture.currentLoadJob()
      assertTrue(oldJob.isActive && !oldJob.isCancelled)
      assertTrue(fixture.state().loading)
      assertEquals(fixture.slowUrl, fixture.state().path)
      val oldCompletionObserved = CountDownLatch(1)
      val oldCompletionCause = AtomicReference<Throwable?>(null)
      val _ = oldJob.invokeOnCompletion { cause ->
        oldCompletionCause.set(cause)
        oldCompletionObserved.countDown()
      }
      fixture.invalidateOnlyThisServerListingCache()
      val parent = fixture.enqueue(fixture.subPath, entries = fixture.subEntries(), hold = true)
      try {
        // Test intervention bypasses only cancellation of A; real up still advances the production generation.
        compose.runOnIdle { fixture.retainActiveLoadForGenerationProbe(oldJob) }
        up()
        awaitRequest(parent)
        val parentJob = fixture.currentLoadJob()
        assertTrue(parentJob !== oldJob)
        parent.release()
        awaitJob(parentJob)
        assertFalse(parentJob.isCancelled)
        assertParentOutcome(authFailure = false)
        val oldStillActiveBeforeRelease = oldJob.isActive && !oldJob.isCancelled
        assertTrue(oldStillActiveBeforeRelease, "A must still be active after B has succeeded")
        assertEquals(1L, oldCompletionObserved.count)
        assertEquals(1L, old.released.count)
        assertEquals(1L, old.dispatcherReturned.count)
        assertFalse(old.timedOut)
        assertFalse(parent.timedOut)

        old.release()
        compose.waitUntil(10_000) { oldJob.isCompleted && oldCompletionObserved.count == 0L }
        compose.waitForIdle()
        assertEquals(0L, oldCompletionObserved.count, "The normal-completion cause must come from an observed callback")
        assertTrue(oldJob.isCompleted)
        assertFalse(oldJob.isCancelled)
        assertNull(oldCompletionCause.get(), "A must finish normally through the uncancelled production call chain")
        assertEquals(0L, old.dispatcherReturned.count)
        assertFalse(old.timedOut)
        assertFalse(parent.timedOut)
        assertParentOutcome(authFailure = false)
        assertFalse(exists("obsolete"))
        assertFalse(fixture.state().entries.any { it.name == "obsolete" })
        assertEquals(listOf(fixture.rootPath, fixture.subPath, fixture.slowPath, fixture.subPath), fixture.requestPaths())
        assertEquals(1, old.requestCount.get())
        assertEquals(1, parent.requestCount.get())
        fixture.assertNetworkScope()
        fixture.record(
          "WEBDAV-UI-05-active-generation-old-${if (oldFailure) "failure" else "success"}",
          mapOf(
            "oldLoadCompletedNormally" to (oldJob.isCompleted && !oldJob.isCancelled && oldCompletionCause.get() == null),
            "oldCompletionCallbackObserved" to (oldCompletionObserved.count == 0L),
            "oldCompletionCause" to (oldCompletionCause.get()?.javaClass?.name ?: JSONObject.NULL),
            "oldStillActiveBeforeRelease" to oldStillActiveBeforeRelease, "reflectionIntervention" to true,
            "oldPlannedStatus" to old.status, "parentStatus" to parent.status,
            "oldDispatcherReturned" to (old.dispatcherReturned.count == 0L), "directVmCatchObserved" to false,
            "cancelledResultDeliveryClaimed" to false, "outsideRootRequests" to 0,
          ),
          activeGenerationProbe = true,
        )
      } finally {
        parent.release()
      }
    } finally {
      old.release()
    }
  }

  private fun enterSub() {
    val child = fixture.enqueue(fixture.subPath, entries = fixture.subEntries(), hold = true)
    clickEntry("sub")
    awaitRequest(child)
    child.release()
    awaitLoads()
    assertEquals(fixture.subUrl, fixture.state().path)
    assertFalse(fixture.state().loading)
    assertNull(fixture.state().error)
    assertEquals(listOf("slow-child"), fixture.state().entries.map { it.name })
    val _ = compose.onNodeWithText("sub").assertIsDisplayed()
    val _ = compose.onNodeWithText("slow-child").assertIsDisplayed()
    fixture.assertNetworkScope()
  }

  private fun assertParentOutcome(authFailure: Boolean) {
    if (!authFailure) {
      assertEquals(fixture.subUrl, fixture.state().path)
      assertFalse(fixture.state().loading)
      assertNull(fixture.state().error)
      assertEquals(listOf("slow-child"), fixture.state().entries.map { it.name })
      val _ = compose.onNodeWithText("sub").assertIsDisplayed()
      val _ = compose.onNodeWithText("slow-child").assertIsDisplayed()
    } else {
      val state = fixture.state()
      assertEquals(fixture.subUrl, state.path, "Failed parent load retains the requested path for retry")
      assertFalse(state.loading)
      assertEquals(WebDavBrowseError.Auth, state.error)
      assertTrue(state.entries.isEmpty(), "Failed navigation must not retain entries from another directory")
      val _ = compose.onNodeWithText("sub").assertIsDisplayed()
      val _ = compose.onNodeWithText(text(StringsR.string.webdav_error_auth)).assertIsDisplayed()
      assertFalse(exists(text(StringsR.string.webdav_error)))
      assertFalse(exists("slow-child"), "Failed navigation must not display stale entries")
    }
    val _ = compose.onNodeWithContentDescription(text(StringsR.string.webdav_browse_up)).assertIsEnabled()
    assertFalse(exists("obsolete"))
  }

  private fun assertRoot(current: Boolean) {
    val state = fixture.state()
    assertEquals(fixture.rootUrl, state.path)
    assertFalse(state.loading)
    assertNull(state.error)
    val expected = if (current) listOf("parent-current.mp3", "sub") else listOf("sub")
    assertEquals(expected, state.entries.map { it.name }.sorted())
    assertFalse(exists(fixture.rootUrl), "The server root title must not expose its URL")
    val _ = compose.onNodeWithText("sub").assertIsDisplayed()
    if (current) {
      val _ = compose.onNodeWithText("parent-current.mp3").assertIsDisplayed()
    }
    assertFalse(exists(text(StringsR.string.webdav_error)))
    assertFalse(exists(text(StringsR.string.webdav_error_auth)))
  }

  private fun up() {
    val _ = compose.onNodeWithContentDescription(text(StringsR.string.webdav_browse_up)).performClick()
  }
  private fun clickEntry(name: String) {
    val _ = compose.onNodeWithText(name).performClick()
  }
  private fun text(resource: Int): String = context.getString(resource)
  private fun exists(value: String): Boolean = compose.onAllNodes(hasText(value)).fetchSemanticsNodes().isNotEmpty()
  private fun awaitRequest(gate: WebDavBrowseTimingDeviceFixtures.ReplyGate) {
    compose.waitUntil(10_000) { gate.arrived.count == 0L }
    assertFalse(gate.timedOut)
  }
  private fun awaitJob(job: Job) {
    compose.waitUntil(10_000) { job.isCompleted }
    compose.waitForIdle()
  }
  private fun awaitLoads() {
    compose.waitUntil(10_000) { fixture.loadsDone() }
    compose.waitForIdle()
  }
}
