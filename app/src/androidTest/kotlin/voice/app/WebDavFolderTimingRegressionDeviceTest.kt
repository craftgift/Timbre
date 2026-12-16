package voice.app

import android.app.Application
import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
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
import voice.features.webdav.WebDavBackupFolderScreen
import voice.features.webdav.WebDavBrowseError
import voice.navigation.NavigationCommand
import voice.navigation.Origin
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import voice.core.strings.R as StringsR

@RunWith(AndroidJUnit4::class)
class WebDavFolderTimingRegressionDeviceTest {
  @Suppress("DEPRECATION")
  @get:Rule
  val compose = createComposeRule()
  private lateinit var context: Context
  private lateinit var fixture: WebDavFolderTimingDeviceFixtures
  private val contentShown = mutableStateOf(true)
  private var contentInstalled = false

  @Before
  fun prepare() {
    val application: Application = ApplicationProvider.getApplicationContext()
    assertEquals(WEBDAV_TIMING_PACKAGE, application.packageName)
    context = application
    fixture = WebDavFolderTimingDeviceFixtures.create(application)
    contentInstalled = true
    compose.setContent { if (contentShown.value) VoiceTheme { WebDavBackupFolderScreen(Origin.Default) } }
    awaitRequest(fixture.initialRoot)
  }

  @After
  fun cleanup() {
    var uiUnmounted = false
    try {
      if (contentInstalled) {
        compose.runOnIdle { contentShown.value = false }
        compose.waitForIdle()
        uiUnmounted = true
      }
    } finally {
      if (::fixture.isInitialized) fixture.close(uiUnmounted = uiUnmounted)
    }
  }

  @Test
  fun ui07_initialLoadingCannotCommitUnverifiedRoot() {
    assertTrue(fixture.state().loading)
    assertEquals(fixture.rootUrl, fixture.state().path)
    val _ = compose.onNodeWithText(useText()).assertIsDisplayed().assertIsNotEnabled()
    touchUse(times = 3)
    compose.waitForIdle()
    assertUnchangedTarget()
    assertEquals(1L, fixture.initialRoot.released.count)
    releaseRoot()
    assertUnchangedTarget()
    fixture.record(
      "WEBDAV-UI-07-initial-loading",
      mapOf(
        "disabledButtonTouches" to 3,
        "initialRequestCount" to fixture.initialRoot.requests.get(),
      ),
    )
  }

  @Test
  fun ui07_loadingChildCannotCommitPreviousRoot() {
    releaseRoot()
    val child = fixture.enqueue(fixture.subPath, entries = fixture.subEntries(), hold = true)
    clickEntry("sub")
    awaitRequest(child)
    assertTrue(fixture.state().loading)
    assertEquals(fixture.rootUrl, fixture.state().path)
    val _ = compose.onNodeWithText(useText()).assertIsNotEnabled()
    touchUse(times = 3)
    compose.waitForIdle()
    assertUnchangedTarget()
    assertEquals(1L, child.released.count)
    child.release()
    awaitOperations()
    assertChild()
    assertUnchangedTarget()
    fixture.record("WEBDAV-UI-07-child-loading", mapOf("disabledButtonTouches" to 3, "childRequestCount" to child.requests.get()))
  }

  @Test
  fun ui07_failedChildGenericCannotBeSubmitted() {
    assertFailedChild(status = 500)
  }

  @Test
  fun ui07_failedChildAuthCannotBeSubmitted() {
    assertFailedChild(status = 401)
  }

  @Test
  fun ui07_repeatedChildCommitWritesAndReturnsOnlyOnce() {
    releaseRoot()
    enterChild()
    val save = fixture.saveGate()
    touchUse(times = 4)
    compose.waitUntil(10_000) { save.entered.isCompleted }
    compose.waitForIdle()
    assertTrue(fixture.state().saving)
    val _ = compose.onNodeWithText(useText()).assertIsNotEnabled()
    val _ = compose.onNodeWithContentDescription(text(StringsR.string.common_action_close)).assertIsNotEnabled()
    val _ = compose.onNodeWithContentDescription(text(StringsR.string.webdav_browse_up)).assertIsNotEnabled()
    assertEquals(1, fixture.targets.calls.get())
    assertEquals(0, fixture.targets.commits.get())
    assertEquals(0, fixture.writesAfterSeed())
    assertEquals(0, fixture.backEvents())
    assertNull(fixture.location())
    assertNull(fixture.readTarget().folderUrl)
    assertEquals(fixture.readTarget(), fixture.readTargetFile())
    save.release()
    awaitSavedChild()
    fixture.record(
      "WEBDAV-UI-07-repeated-commit",
      mapOf(
        "touchesInSingleTouchBlock" to 4,
        "targetCallsWhilePending" to 1,
        "completedUpdatesAfterRelease" to 1,
        "navigationGoBackEvents" to 1,
      ),
    )
  }

  @Test
  fun control_successfullyLoadedChildCommitsRealTarget() {
    releaseRoot()
    enterChild()
    val _ = compose.onNodeWithText(useText()).assertIsEnabled().performClick()
    awaitSavedChild()
    fixture.record("control-loaded-child-commit", mapOf("semanticCommitClicks" to 1, "navigationGoBackEvents" to 1))
  }

  @Test
  fun ui05_activeCancelledChildSuccessCannotReplaceParentSuccess() {
    assertParentWins(oldFailure = false)
  }

  @Test
  fun ui05_activeCancelledChildFailureCannotReplaceParentSuccess() {
    assertParentWins(oldFailure = true)
  }

  @Test
  fun ui05_lateActiveSuccessCannotReplaceParentSuccess() {
    assertActiveOldParentWins(oldFailure = false)
  }

  @Test
  fun ui05_lateActiveFailureCannotReplaceParentSuccess() {
    assertActiveOldParentWins(oldFailure = true)
  }

  private fun assertFailedChild(status: Int) {
    releaseRoot()
    val failed = fixture.enqueue(fixture.subPath, status = status, hold = true)
    clickEntry("sub")
    awaitRequest(failed)
    failed.release()
    awaitOperations()
    val state = fixture.state()
    assertFalse(state.loading)
    assertEquals(fixture.rootUrl, state.path, "Failed child keeps the last verified root in state")
    assertEquals(if (status == 401) WebDavBrowseError.Auth else WebDavBrowseError.Generic, state.error)
    val _ = compose.onNodeWithText(
      text(
        if (status ==
          401
        ) {
          StringsR.string.webdav_error_auth
        } else {
          StringsR.string.webdav_error
        },
      ),
    ).assertIsDisplayed()
    compose.onNodeWithText(useText()).assertDoesNotExist()
    assertUnchangedTarget()
    fixture.record(
      "WEBDAV-UI-07-failed-child-$status",
      mapOf(
        "failedRequestStatus" to status,
        "submitButtonAbsent" to true,
        "directVmCommitInvoked" to false,
      ),
    )
  }

  private fun assertParentWins(oldFailure: Boolean) {
    releaseRoot()
    enterChild()
    val old = fixture.enqueue(
      fixture.slowPath,
      status = if (oldFailure) 500 else 207,
      entries = if (oldFailure) emptyList() else fixture.obsoleteEntries(),
      hold = true,
    )
    clickEntry("slow-child")
    awaitRequest(old)
    val oldJob = fixture.currentLoadJob()
    assertTrue(oldJob.isActive && !oldJob.isCancelled)
    assertTrue(fixture.state().loading)
    assertEquals(fixture.subUrl, fixture.state().path)
    fixture.invalidateOnlyThisServerListingCache()
    val parent = fixture.enqueue(fixture.rootPath, entries = fixture.rootEntries(current = true), hold = true)
    val _ = compose.onNodeWithContentDescription(text(StringsR.string.webdav_browse_up)).assertIsEnabled().performClick()
    awaitRequest(parent)
    val parentJob = fixture.currentLoadJob()
    assertTrue(parentJob !== oldJob)
    awaitJob(oldJob)
    assertTrue(oldJob.isCancelled)
    assertEquals(1L, old.released.count)
    parent.release()
    awaitJob(parentJob)
    assertFalse(parentJob.isCancelled)
    assertRoot(current = true)
    assertEquals(1L, old.dispatcherReturned.count)
    assertFalse(old.timedOut)
    old.release()
    compose.waitUntil(10_000) { old.dispatcherReturned.count == 0L }
    compose.waitForIdle()
    assertTrue(oldJob.isCancelled && oldJob.isCompleted)
    assertRoot(current = true)
    assertFalse(exists("obsolete"))
    assertEquals(listOf(fixture.rootPath, fixture.subPath, fixture.slowPath, fixture.rootPath), fixture.requestPaths())
    assertEquals(1, old.requests.get())
    assertEquals(1, parent.requests.get())
    assertUnchangedTarget()
    fixture.record(
      "WEBDAV-UI-05-folder-active-cancel-old-${if (oldFailure) "failure" else "success"}",
      mapOf(
        "oldJobCancelled" to oldJob.isCancelled,
        "oldJobCompleted" to oldJob.isCompleted,
        "oldPlannedStatus" to old.status,
        "parentStatus" to parent.status,
        "oldDispatcherReturned" to true,
        "deliveredStaleResultVerified" to false,
      ),
    )
  }

  private fun assertActiveOldParentWins(oldFailure: Boolean) {
    releaseRoot()
    enterChild()
    val old = fixture.enqueue(
      fixture.slowPath,
      status = if (oldFailure) 500 else 207,
      entries = if (oldFailure) emptyList() else fixture.obsoleteEntries(),
      hold = true,
    )
    try {
      clickEntry("slow-child")
      awaitRequest(old)
      val oldJob = fixture.currentLoadJob()
      assertTrue(oldJob.isActive && !oldJob.isCancelled)
      assertTrue(fixture.state().loading)
      assertEquals(fixture.subUrl, fixture.state().path)
      val oldCompletionObserved = CountDownLatch(1)
      val oldCompletionCause = AtomicReference<Throwable?>(null)
      val _ = oldJob.invokeOnCompletion { cause ->
        oldCompletionCause.set(cause)
        oldCompletionObserved.countDown()
      }
      fixture.invalidateOnlyThisServerListingCache()
      val parent = fixture.enqueue(fixture.rootPath, entries = fixture.rootEntries(current = true), hold = true)
      try {
        // Test intervention bypasses only cancellation of A; real up still advances the production generation.
        compose.runOnIdle { fixture.retainActiveLoadForGenerationProbe(oldJob) }
        val _ = compose.onNodeWithContentDescription(text(StringsR.string.webdav_browse_up)).assertIsEnabled().performClick()
        awaitRequest(parent)
        val parentJob = fixture.currentLoadJob()
        assertTrue(parentJob !== oldJob)
        parent.release()
        awaitJob(parentJob)
        assertFalse(parentJob.isCancelled)
        assertRoot(current = true)
        assertUnchangedTarget()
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
        assertRoot(current = true)
        assertFalse(exists("obsolete"))
        assertFalse(fixture.state().entries.any { it.name == "obsolete" })
        assertEquals(listOf(fixture.rootPath, fixture.subPath, fixture.slowPath, fixture.rootPath), fixture.requestPaths())
        assertEquals(1, old.requests.get())
        assertEquals(1, parent.requests.get())
        assertUnchangedTarget()
        fixture.record(
          "WEBDAV-UI-05-folder-active-generation-old-${if (oldFailure) "failure" else "success"}",
          mapOf(
            "oldLoadCompletedNormally" to (oldJob.isCompleted && !oldJob.isCancelled && oldCompletionCause.get() == null),
            "oldCompletionCallbackObserved" to (oldCompletionObserved.count == 0L),
            "oldCompletionCause" to (oldCompletionCause.get()?.javaClass?.name ?: JSONObject.NULL),
            "oldStillActiveBeforeRelease" to oldStillActiveBeforeRelease, "reflectionIntervention" to true,
            "oldPlannedStatus" to old.status, "parentStatus" to parent.status,
            "oldDispatcherReturned" to (old.dispatcherReturned.count == 0L), "directVmCatchObserved" to false,
            "cancelledResultDeliveryClaimed" to false,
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

  private fun releaseRoot() {
    fixture.initialRoot.release()
    awaitOperations()
    assertRoot(current = false)
  }
  private fun enterChild() {
    val child = fixture.enqueue(fixture.subPath, entries = fixture.subEntries(), hold = true)
    clickEntry("sub")
    awaitRequest(child)
    child.release()
    awaitOperations()
    assertChild()
  }
  private fun assertChild() {
    val state = fixture.state()
    assertEquals(fixture.subUrl, state.path)
    assertFalse(state.loading)
    assertNull(state.error)
    assertEquals(listOf("slow-child"), state.entries.map { it.name })
    val _ = compose.onNodeWithText("${fixture.serverName}/sub").assertIsDisplayed()
    val _ = compose.onNodeWithText("slow-child").assertIsDisplayed()
    val _ = compose.onNodeWithText(useText()).assertIsEnabled()
  }
  private fun assertRoot(current: Boolean) {
    val state = fixture.state()
    assertEquals(fixture.rootUrl, state.path)
    assertFalse(state.loading)
    assertNull(state.error)
    assertEquals(if (current) listOf("parent-current", "sub") else listOf("sub"), state.entries.map { it.name })
    val _ = compose.onNodeWithText("${fixture.serverName}/").assertIsDisplayed()
    val _ = compose.onNodeWithText("sub").assertIsDisplayed()
    if (current) {
      val _ = compose.onNodeWithText("parent-current").assertIsDisplayed()
    }
    val _ = compose.onNodeWithText(useText()).assertIsEnabled()
    assertFalse(exists(text(StringsR.string.webdav_error)))
    assertFalse(exists(text(StringsR.string.webdav_error_auth)))
  }
  private fun awaitSavedChild() {
    awaitOperations()
    compose.waitUntil(10_000) { fixture.backEvents() >= 1 }
    compose.waitForIdle()
    assertEquals(1, fixture.targets.calls.get())
    assertEquals(1, fixture.targets.commits.get())
    assertEquals(1, fixture.writesAfterSeed())
    assertEquals(listOf(NavigationCommand.GoBack), fixture.allNavigation())
    val persisted = fixture.readTarget()
    assertEquals(fixture.serverId, persisted.serverId)
    assertEquals(fixture.subUrl, persisted.folderUrl)
    assertEquals(persisted, fixture.readTargetFile())
    assertEquals(fixture.serverId, fixture.location()?.serverId)
    assertEquals(fixture.subUrl, fixture.location()?.folderUrl)
    assertEquals(listOf(fixture.rootPath, fixture.subPath), fixture.requestPaths())
    fixture.assertFixtureHealthy()
  }
  private fun assertUnchangedTarget() {
    assertEquals(0, fixture.targets.calls.get())
    assertEquals(0, fixture.targets.commits.get())
    assertEquals(0, fixture.writesAfterSeed())
    assertEquals(emptyList(), fixture.allNavigation())
    assertNull(fixture.readTarget().serverId)
    assertNull(fixture.readTarget().folderUrl)
    assertEquals(fixture.readTarget(), fixture.readTargetFile())
    assertNull(fixture.location())
    fixture.assertFixtureHealthy()
  }
  private fun touchUse(times: Int) {
    val _ = compose.onNodeWithText(useText()).performTouchInput { repeat(times) { click() } }
  }
  private fun clickEntry(name: String) {
    val _ = compose.onNodeWithText(name).performClick()
  }
  private fun exists(value: String): Boolean = compose.onAllNodes(hasText(value)).fetchSemanticsNodes().isNotEmpty()
  private fun useText(): String = text(StringsR.string.webdav_backup_folder_use)
  private fun text(resource: Int): String = context.getString(resource)
  private fun awaitRequest(gate: WebDavFolderTimingDeviceFixtures.ReplyGate) {
    compose.waitUntil(10_000) { gate.arrived.count == 0L }
    assertFalse(gate.timedOut)
  }
  private fun awaitJob(job: Job) {
    compose.waitUntil(10_000) { job.isCompleted }
    compose.waitForIdle()
    fixture.assertFixtureHealthy()
  }
  private fun awaitOperations() {
    compose.waitUntil(10_000) { fixture.operationsDone() }
    compose.waitForIdle()
    fixture.assertFixtureHealthy()
  }
}
