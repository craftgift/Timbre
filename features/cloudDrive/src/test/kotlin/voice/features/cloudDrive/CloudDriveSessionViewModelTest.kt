package voice.features.cloudDrive

import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import voice.core.cloudDrive.CloudDriveAccount
import voice.core.cloudDrive.CloudDriveAuthenticationException
import voice.core.cloudDrive.CloudDriveLibrary
import voice.core.common.DispatcherProvider
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import kotlin.test.Test
import kotlin.test.assertEquals

class CloudDriveSessionViewModelTest {
  private val library = mockk<CloudDriveLibrary>()
  private val navigator = mockk<Navigator>(relaxed = true)
  private val account = CloudDriveAccount("quark:1", "quark", "Reader", "encrypted")

  @Test
  fun `failed account read can be retried without writing settings`() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val model = CloudDriveSettingsViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), Origin.Default)
    every { library.accounts() } returns kotlinx.coroutines.flow.flow { throw java.io.IOException("unavailable") }
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      var initial = awaitItem()
      while (!initial.storageUnavailable) initial = awaitItem()
      every { library.accounts() } returns flowOf(listOf(account))
      model.retryRead()
      var restored = awaitItem()
      while (restored.accounts.isEmpty()) restored = awaitItem()
      assertEquals(false, restored.storageUnavailable)
      assertEquals(listOf(account), restored.accounts)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `import without an account opens sign in and with an account opens browsing`() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val model = CloudDriveSettingsViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), Origin.Default)
    every { library.accounts() } returns flowOf(emptyList())
    model.browse("quark")
    verify { navigator.goTo(Destination.CloudDriveLogin("quark", Origin.Default)) }
    every { library.accounts() } returns flowOf(listOf(account))
    model.browse("quark")
    verify { navigator.goTo(Destination.CloudDriveBrowse(account.id, Origin.Default)) }
    model.stop()
  }

  @Test
  fun `accepted logout still runs when back precedes dispatcher start`() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val model = CloudDriveSettingsViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), Origin.Default)
    coEvery { library.logout(account.id) } returns Unit

    model.logout(account.id)
    model.back()
    testScheduler.runCurrent()

    coVerify(exactly = 1) { library.logout(account.id) }
    verify(exactly = 1) { navigator.goBack() }
    verify(exactly = 0) { navigator.goTo(any()) }
  }

  @Test
  fun `back still cancels browsing before dispatcher start`() = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val model = CloudDriveSettingsViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), Origin.Default)
    every { library.accounts() } returns flowOf(listOf(account))

    model.browse("quark")
    model.back()
    testScheduler.runCurrent()

    verify(exactly = 0) { val _ = library.accounts() }
    verify(exactly = 0) { navigator.goTo(any()) }
  }

  @Test
  fun `login only returns after server validation succeeds`() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val model = CloudDriveLoginViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), "quark")
    coEvery { library.login("quark", any()) } throws CloudDriveAuthenticationException()
    model.finish("session=invalid")
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(CloudDriveError.Authentication, awaitItem().error)
    }
    verify(exactly = 0) { navigator.goBack() }
    coEvery { library.login("quark", any()) } returns account
    model.finish("session=valid")
    verify(exactly = 1) { navigator.goBack() }
    model.stop()
  }

  @Test
  fun `empty cookie does not call server and cancelling validation ignores late success`() = runTest {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    val model = CloudDriveLoginViewModel(library, navigator, DispatcherProvider(dispatcher, dispatcher, dispatcher), "quark")
    model.finish("")
    coVerify(exactly = 0) { val _ = library.login(any(), any()) }
    val result = CompletableDeferred<CloudDriveAccount>()
    coEvery { library.login("quark", any()) } coAnswers { withContext(NonCancellable) { result.await() } }
    model.finish("session=test")
    model.finish("session=test")
    model.stop()
    val _ = result.complete(account)
    testScheduler.runCurrent()
    coVerify(exactly = 1) { val _ = library.login(any(), any()) }
    verify(exactly = 0) { navigator.goBack() }
  }
}
