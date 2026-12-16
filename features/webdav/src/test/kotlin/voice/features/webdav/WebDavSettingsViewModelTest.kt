package voice.features.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavServer
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
class WebDavSettingsViewModelTest {
  private val library = mockk<WebDavLibrary>()
  private val navigator = mockk<Navigator>(relaxed = true)
  private val server = WebDavServer("nas", "NAS", "https://nas.example/dav", "reader", "encrypted")

  @Test
  fun hubOpensImportBackupAndServers() = runTest {
    val viewModel = model()

    viewModel.openImport()
    viewModel.openBackup()
    viewModel.openServers()
    viewModel.back()

    verify(exactly = 1) { navigator.goTo(Destination.WebDavImport(Origin.Default)) }
    verify(exactly = 1) { navigator.goTo(Destination.WebDavBackup(Origin.Default)) }
    verify(exactly = 1) { navigator.goTo(Destination.WebDavServers(Origin.Default)) }
    verify(exactly = 1) { navigator.goBack() }
  }

  @Test
  fun mappingWithoutServersOpensServerConfiguration() = runTest {
    every { library.servers() } returns flowOf(emptyList())
    model().openBookFolders()
    testScheduler.runCurrent()

    verify(exactly = 1) { navigator.goTo(Destination.WebDavServers(Origin.Default)) }
  }

  @Test
  fun mappingWithOneServerOpensItsBrowser() = runTest {
    every { library.servers() } returns flowOf(listOf(server))
    model().openBookFolders()
    testScheduler.runCurrent()

    verify(exactly = 1) { navigator.goTo(Destination.WebDavBrowse(server.id)) }
  }

  @Test
  fun mappingWithMultipleServersAllowsSelectionAndDismissal() = runTest {
    val servers = listOf(server, server.copy(id = "other", name = "Other NAS"))
    every { library.servers() } returns flowOf(servers)
    val viewModel = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      assertNull(awaitItem().serverPicker)
      viewModel.openBookFolders()
      assertEquals(servers, awaitItem().serverPicker)
      verify(exactly = 0) { navigator.goTo(any()) }

      viewModel.dismissServerPicker()
      assertNull(awaitItem().serverPicker)
      verify(exactly = 0) { navigator.goTo(any()) }

      viewModel.openBookFolders()
      assertEquals(servers, awaitItem().serverPicker)
      viewModel.browseServer("other")
      assertNull(awaitItem().serverPicker)
      verify(exactly = 1) { navigator.goTo(Destination.WebDavBrowse("other")) }
    }
  }

  private fun TestScope.model(): WebDavSettingsViewModel {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return WebDavSettingsViewModel(
      webDavLibrary = library,
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
      navigator = navigator,
      origin = Origin.Default,
    )
  }
}
