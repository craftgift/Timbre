package voice.features.extensions

import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Test
import voice.core.common.DispatcherProvider
import voice.core.extension.ExtensionAuthService
import voice.core.extension.ExtensionManager
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

class ExtensionsActionsTest {

  @Test
  fun `opening the source url navigates to the website`() {
    val navigator = mockk<Navigator>(relaxed = true)
    val dispatcher = UnconfinedTestDispatcher()
    val model = ExtensionsViewModel(
      application = mockk(relaxed = true),
      extensionManager = mockk<ExtensionManager>(relaxed = true),
      authService = mockk<ExtensionAuthService>(relaxed = true),
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
      navigator = navigator,
      origin = Origin.Default,
    )

    model.openSourceUrl()

    verify(exactly = 1) { navigator.goTo(Destination.Website("https://pan.quark.cn/s/b7d1d2430fbc")) }
  }
}
