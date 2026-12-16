package voice.features.folderPicker.addcontent

import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import voice.core.common.DispatcherProvider
import voice.core.extension.ExtensionManager
import voice.core.extension.engine.ExtensionManifest
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import kotlin.test.Test

class AddContentImportRegressionTest {
  @Test
  fun successfulImportNavigatesForBothOrigins() = runTest {
    assertImportNavigation(Origin.Default, leaveBeforeCompletion = false)
    assertImportNavigation(Origin.Onboarding, leaveBeforeCompletion = false)
  }

  @Test
  fun leavingDefaultImportPageSuppressesLateRootReplacement() = runTest {
    assertImportNavigation(Origin.Default, leaveBeforeCompletion = false)
    assertImportNavigation(Origin.Default, leaveBeforeCompletion = true)
  }

  @Test
  fun leavingOnboardingImportPageSuppressesLateCompletionNavigation() = runTest {
    assertImportNavigation(Origin.Onboarding, leaveBeforeCompletion = false)
    assertImportNavigation(Origin.Onboarding, leaveBeforeCompletion = true)
  }

  private fun TestScope.assertImportNavigation(
    origin: Origin,
    leaveBeforeCompletion: Boolean,
  ) {
    val manager = mockk<ExtensionManager>()
    val navigator = mockk<Navigator>(relaxed = true)
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val result = CompletableDeferred<ExtensionManifest>()
    coEvery { manager.installFromUrl(IMPORT_URL) } coAnswers { result.await() }
    val model = AddContentViewModel(manager, DispatcherProvider(dispatcher, dispatcher, dispatcher), navigator, origin)

    model.importSource(SourceImport.Url(IMPORT_URL))
    if (leaveBeforeCompletion) model.back()
    val _ = result.complete(ExtensionManifest("validation.set02", "SET02 validation", "1.0.0"))
    testScheduler.runCurrent()

    if (leaveBeforeCompletion) {
      verify(exactly = 1) { navigator.goBack() }
      verify(exactly = 0) { navigator.setRoot(any()) }
      verify(exactly = 0) { navigator.goTo(any()) }
    } else {
      verify(exactly = 1) { navigator.setRoot(Destination.BookOverview) }
      verify(exactly = 0) { navigator.goTo(any()) }
    }
  }

  private companion object {
    const val IMPORT_URL = "http://127.0.0.1/SET02-controlled.jdr"
  }
}
