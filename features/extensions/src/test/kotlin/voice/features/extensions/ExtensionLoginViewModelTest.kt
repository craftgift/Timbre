package voice.features.extensions

import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import voice.core.common.DispatcherProvider
import voice.core.extension.ExtensionAuthService
import voice.core.extension.engine.SourceProfile
import voice.navigation.Navigator
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ExtensionLoginViewModelTest {
  private val auth = mockk<ExtensionAuthService>()
  private val navigator = mockk<Navigator>(relaxUnitFun = true)
  private val profile = SourceProfile("test", "https://m.example.org", loginAltUrl = "https://example.org", canCheckLogin = true)

  private fun TestScope.create(): ExtensionLoginViewModel = ExtensionLoginViewModel(
    application = mockk(relaxed = true),
    authService = auth,
    navigator = navigator,
    dispatcherProvider = DispatcherProvider(mainImmediate = UnconfinedTestDispatcher(testScheduler)),
    sourceId = profile.id,
  )

  @Test
  fun backDuringVerificationOnlyPopsOnce() = runTest {
    coEvery { auth.profile(profile.id) } returns profile
    val result = CompletableDeferred<String>()
    coEvery { auth.completeLogin(any(), any(), any()) } coAnswers { withContext(NonCancellable) { result.await() } }
    val model = create()
    model.finish("test")
    model.back()
    model.back()
    result.complete("ok")
    verify(exactly = 1) { navigator.goBack() }
  }

  @Test
  fun disposalIgnoresLateSuccessAndAllowsRetryAfterRecreation() = runTest {
    coEvery { auth.profile(profile.id) } returns profile
    val result = CompletableDeferred<String>()
    coEvery { auth.completeLogin(any(), any(), any()) } coAnswers { withContext(NonCancellable) { result.await() } }
    val model = create()
    model.finish("test")
    model.stop()
    result.complete("ok")
    verify(exactly = 0) { navigator.goBack() }
    model.finish("retry")
    verify(exactly = 1) { navigator.goBack() }
    model.back()
    verify(exactly = 1) { navigator.goBack() }
  }

  @Test
  fun switchingVersionsOnlyShowsProgressWhilePageLoads() = runTest {
    coEvery { auth.profile(profile.id) } returns profile
    val model = create()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(profile.loginUrl, awaitItem().url)
      for (url in listOf(profile.loginAltUrl, profile.loginUrl)) {
        model.switchVersion()
        val state = awaitItem()
        assertEquals(url, state.url)
        assertTrue(state.showProgress(pageLoading = true))
        assertFalse(state.showProgress(pageLoading = false))
      }
    }
  }

  @Test
  fun missingOrFailedProfileDoesNotWaitForWebView() = runTest {
    coEvery { auth.profile(profile.id) } returns SourceProfile(profile.id) andThenThrows IllegalStateException("failed")
    repeat(2) {
      val model = create()
      backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
        val state = awaitItem()
        assertTrue(state.error != null)
        assertFalse(state.showProgress(pageLoading = true))
      }
    }
  }
}
