package voice.features.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.TurbineTestContext
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavProbeResult
import voice.core.webdav.WebDavServer
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
class WebDavServersRegressionTest {
  private val library = mockk<WebDavLibrary>()
  private val navigator = mockk<Navigator>(relaxed = true)

  init {
    every { library.servers() } returns flowOf(emptyList())
    every { library.undecryptableServerIds() } returns emptySet()
  }

  @Test
  fun ui02_repeatedSaveAcceptsOnlyOneSubmission() = runTest {
    val saved = CompletableDeferred<Unit>()
    var accepted = 0
    coEvery { library.saveServer(any(), any(), any(), any(), any(), any()) } coAnswers {
      accepted++
      saved.await()
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      val _ = awaitState { it.dialog?.name == "A" }
      try {
        viewModel.save()
        viewModel.save()
        testScheduler.runCurrent()
        val acceptedWhilePending = accepted
        saved.complete(Unit)
        testScheduler.runCurrent()

        assertEquals(1, acceptedWhilePending, "One save operation was accepted twice before persistence completed")
        coVerify(exactly = 1) { library.saveServer("A", "$ROOT/A", "reader", "validation-password", false, null) }
        assertNull(states.value.dialog)
      } finally {
        saved.complete(Unit)
        testScheduler.runCurrent()
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  @Test
  fun ui03_oldConnectionResultCannotUpdateReopenedDialog() = runTest {
    val response = CompletableDeferred<WebDavProbeResult>()
    coEvery { library.testConnection(any(), any(), any(), any()) } coAnswers {
      withContext(NonCancellable) { response.await() }
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      viewModel.testConnection()
      val _ = awaitState { it.dialog?.testing == true }
      testScheduler.runCurrent()
      viewModel.dismissDialog()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "B") }
      val _ = awaitState { it.dialog?.name == "B" }
      try {
        response.complete(WebDavProbeResult.Success(true))
        testScheduler.runCurrent()

        val current = assertNotNull(states.value.dialog)
        assertEquals("B", current.name)
        assertEquals("$ROOT/B", current.url)
        assertNull(current.testOutcome, "Configuration A's result was shown in the new B dialog")
        coVerify(exactly = 1) { val _ = library.testConnection("$ROOT/A", "reader", "validation-password", false) }
      } finally {
        response.complete(WebDavProbeResult.Success(true))
        testScheduler.runCurrent()
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  @Test
  fun ui03_editingCredentialsInvalidatesPendingConnectionResult() = runTest {
    val response = CompletableDeferred<WebDavProbeResult>()
    coEvery { library.testConnection(any(), any(), any(), any()) } coAnswers {
      withContext(NonCancellable) { response.await() }
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      viewModel.testConnection()
      val _ = awaitState { it.dialog?.testing == true }
      testScheduler.runCurrent()
      viewModel.updateDialog { it.copy(url = "$ROOT/changed", username = "other-reader", password = "replacement-password") }
      val _ = awaitState { it.dialog?.url == "$ROOT/changed" }
      try {
        response.complete(WebDavProbeResult.Success(true))
        testScheduler.runCurrent()

        val current = assertNotNull(states.value.dialog)
        assertEquals("replacement-password", current.password)
        assertNull(current.testOutcome, "The result for old credentials was applied after the fields changed")
      } finally {
        response.complete(WebDavProbeResult.Success(true))
        testScheduler.runCurrent()
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  @Test
  fun ui03_oldSaveSuccessCannotCloseReopenedDialog() = runTest {
    assertOldSaveCannotChangeNewDialog(fail = false)
  }

  @Test
  fun ui03_oldSaveFailureCannotWriteErrorIntoReopenedDialog() = runTest {
    assertOldSaveCannotChangeNewDialog(fail = true)
  }

  @Test
  fun control_currentConnectionResultIsPublished() = runTest {
    coEvery { library.testConnection(any(), any(), any(), any()) } returns WebDavProbeResult.Success(true)
    val viewModel = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      viewModel.testConnection()
      val current = awaitState { it.dialog?.testOutcome == WebDavTestOutcome.Success }
      assertEquals("A", current.dialog?.name)
      assertEquals(false, current.dialog?.testing)
      coVerify(exactly = 1) { val _ = library.testConnection("$ROOT/A", "reader", "validation-password", false) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun control_singleSavePersistsAndClosesItsOwnDialog() = runTest {
    coEvery { library.saveServer(any(), any(), any(), any(), any(), any()) } returns Unit
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      val _ = awaitState { it.dialog?.name == "A" }
      viewModel.save()
      testScheduler.runCurrent()

      assertNull(states.value.dialog)
      coVerify(exactly = 1) { library.saveServer("A", "$ROOT/A", "reader", "validation-password", false, null) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `failed server read can be retried from the same screen`() = runTest {
    val server = WebDavServer("nas", "NAS", ROOT, "reader", "cipher", false)
    var failed = true
    every { library.servers() } returns flow {
      if (failed) throw IOException("read failed")
      emit(listOf(server))
    }
    val viewModel = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      val _ = awaitState { it.loadFailed }
      failed = false
      viewModel.retryLoad()
      val restored = awaitState { it.servers == listOf(server) }
      assertEquals(false, restored.loadFailed)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `failed deletion keeps a retryable dialog and ignores repeated confirmation`() = runTest {
    val server = WebDavServer("nas", "NAS", ROOT, "reader", "cipher", false)
    var attempts = 0
    coEvery { library.deleteServer(server.id) } coAnswers {
      if (++attempts == 1) throw IOException("write failed")
    }
    val viewModel = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      awaitItem()
      viewModel.requestDelete(server)
      viewModel.confirmDelete()
      viewModel.confirmDelete()
      val failed = awaitState { it.deleteFailed }
      assertEquals(false, failed.deleting)
      assertEquals(server, failed.deleteCandidate)
      assertEquals(1, attempts)
      viewModel.confirmDelete()
      val _ = awaitState { it.deleteCandidate == null }
      assertEquals(2, attempts)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun confirmedDeleteRemovesServerAndClearsCandidate() = runTest {
    val server = WebDavServer("nas", "NAS", ROOT, "reader", "cipher", false)
    coEvery { library.deleteServer(server.id) } returns Unit
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.requestDelete(server)
      val _ = awaitState { it.deleteCandidate == server }
      viewModel.confirmDelete()
      testScheduler.runCurrent()

      assertNull(states.value.deleteCandidate)
      coVerify(exactly = 1) { library.deleteServer(server.id) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  private suspend fun TestScope.assertOldSaveCannotChangeNewDialog(fail: Boolean) {
    val response = CompletableDeferred<Unit>()
    coEvery { library.saveServer(any(), any(), any(), any(), any(), any()) } coAnswers {
      withContext(NonCancellable) { response.await() }
      if (fail) throw IOException("validation save failed")
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      awaitItem()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "A") }
      val _ = awaitState { it.dialog?.name == "A" }
      viewModel.save()
      testScheduler.runCurrent()
      coVerify(exactly = 1) { library.saveServer("A", "$ROOT/A", "reader", "validation-password", false, null) }
      viewModel.dismissDialog()
      viewModel.addServer()
      viewModel.updateDialog { configured(it, "B") }
      val _ = awaitState { it.dialog?.name == "B" }
      try {
        response.complete(Unit)
        testScheduler.runCurrent()

        val current = assertNotNull(states.value.dialog, "Configuration A's completed save closed the new B dialog")
        assertEquals("B", current.name)
        assertEquals("$ROOT/B", current.url)
        assertNull(current.testOutcome, "Configuration A's save error was written into the new B dialog")
      } finally {
        response.complete(Unit)
        testScheduler.runCurrent()
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  private fun configured(
    dialog: WebDavServerDialog,
    name: String,
  ): WebDavServerDialog = dialog.copy(
    name = name,
    url = "$ROOT/$name",
    username = "reader",
    password = "validation-password",
  )

  private fun TestScope.model(): WebDavServersViewModel {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return WebDavServersViewModel(
      webDavLibrary = library,
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
      navigator = navigator,
      origin = Origin.Default,
    )
  }

  private suspend fun TurbineTestContext<WebDavServersViewState>.awaitState(
    predicate: (WebDavServersViewState) -> Boolean,
  ): WebDavServersViewState {
    var state = awaitItem()
    while (!predicate(state)) state = awaitItem()
    return state
  }

  private companion object {
    const val ROOT = "https://nas.example/dav"
  }
}
