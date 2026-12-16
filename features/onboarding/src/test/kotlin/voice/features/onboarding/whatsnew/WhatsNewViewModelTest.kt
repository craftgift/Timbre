package voice.features.onboarding.whatsnew

import androidx.datastore.core.DataStore
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import voice.core.common.AppInfoProvider
import voice.core.common.DispatcherProvider
import voice.navigation.Destination
import voice.navigation.Navigator
import kotlin.test.Test
import kotlin.test.assertEquals

class WhatsNewViewModelTest {

  @Test
  fun `finish records the install stamp and opens the library`() = runTest {
    val navigator = mockk<Navigator>(relaxed = true)
    val seen = MemoryStore(1_000L)
    val model = model(navigator, seen)

    model.finish()
    advance()

    assertEquals(2_000L, seen.value)
    verify(exactly = 1) { navigator.setRoot(Destination.BookOverview) }
    verify(exactly = 0) { navigator.goTo(any()) }
  }

  @Test
  fun `new install records the install stamp and opens the library`() = runTest {
    val navigator = mockk<Navigator>(relaxed = true)
    val seen = MemoryStore(0L)
    val model = model(navigator, seen)

    model.finish()
    advance()

    assertEquals(2_000L, seen.value)
    verify(exactly = 1) { navigator.setRoot(Destination.BookOverview) }
  }

  @Test
  fun `repeated finish navigates only once`() = runTest {
    val navigator = mockk<Navigator>(relaxed = true)
    val seen = MemoryStore(0L)
    val model = model(navigator, seen)

    model.finish()
    model.finish()
    advance()

    verify(exactly = 1) { navigator.setRoot(Destination.BookOverview) }
  }

  private fun TestScope.model(
    navigator: Navigator,
    seen: MemoryStore<Long>,
  ): WhatsNewViewModel {
    val dispatcher = UnconfinedTestDispatcher(testScheduler)
    return WhatsNewViewModel(
      navigator = navigator,
      appInfoProvider = object : AppInfoProvider {
        override val versionName: String = "5.1"
        override val installStamp: Long = 2_000L
        override val analyticsIncluded: Boolean = false
        override val supportDevelopmentIncluded: Boolean = false
      },
      seenInstallStore = seen,
      dispatcherProvider = DispatcherProvider(main = dispatcher, io = dispatcher, mainImmediate = dispatcher),
    )
  }

  private fun TestScope.advance() {
    testScheduler.runCurrent()
  }
}

private class MemoryStore<T>(initial: T) : DataStore<T> {
  private val state = MutableStateFlow(initial)
  val value: T get() = state.value
  override val data: Flow<T> get() = state
  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    return state.updateAndGet { transform(it) }
  }
}
