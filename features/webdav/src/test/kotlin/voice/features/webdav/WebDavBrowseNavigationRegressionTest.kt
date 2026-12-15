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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.core.playback.PlayerController
import voice.core.webdav.WebDavBookSource
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavPlayback
import voice.core.webdav.WebDavResource
import voice.core.webdav.WebDavServer
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavBrowseNavigationRegressionTest {
  private val library = mockk<WebDavLibrary>()
  private val playback = mockk<WebDavPlayback>()
  private val player = mockk<PlayerController>(relaxed = true)
  private val navigator = mockk<Navigator>(relaxed = true)
  private val sub = resource("$ROOT/sub", "sub")
  private val slow = resource("$ROOT/sub/slow-child", "slow-child")

  init {
    every { library.bookSources() } returns flowOf(emptyList())
    coEvery { library.server(SERVER_ID) } returns WebDavServer(SERVER_ID, "NAS", ROOT, "reader", "encrypted")
    coEvery { library.list(SERVER_ID, "$ROOT/", any()) } returns listOf(sub)
    coEvery { library.list(SERVER_ID, "${sub.url}/", any()) } returns listOf(slow)
  }

  @Test
  fun ui05_oldBrowseSuccessCannotReplaceLaterParentNavigation() = runTest {
    assertParentNavigationWins(fail = false)
  }

  @Test
  fun ui05_oldBrowseFailureCannotReplaceLaterParentSuccess() = runTest {
    assertParentNavigationWins(fail = true)
  }

  @Test
  fun ui06_parentAtConfiguredRootCannotBrowseOutsideCredentialScope() = runTest {
    val parent = ROOT.substringBeforeLast('/')
    coEvery { library.list(SERVER_ID, "$parent/", any()) } returns listOf(resource("$parent/private", "private"))
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      val initial = awaitState { !it.loading }
      assertEquals(ROOT, initial.path)
      assertNull(initial.error)

      viewModel.up()
      testScheduler.runCurrent()

      coVerify(exactly = 0) { val _ = library.list(SERVER_ID, "$parent/", any()) }
      assertEquals(ROOT, states.value.path, "The last parent navigation escaped the configured server base")
      assertEquals(listOf(sub.url), states.value.entries.map { it.url })
      assertNull(states.value.error)
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun control_browseChildThenParentReturnsToConfiguredRoot() = runTest {
    val viewModel = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      val root = awaitState { !it.loading }
      viewModel.open(root.entries.single())
      val child = awaitState { !it.loading && it.path == sub.url }
      assertEquals(listOf(slow.url), child.entries.map { it.url })
      viewModel.up()
      val parent = awaitState { !it.loading && it.path == ROOT }
      assertEquals(listOf(sub.url), parent.entries.map { it.url })
      assertNull(parent.error)
      coVerify(exactly = 2) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `mapped entry loads its folder directly and repeated start does not reload`() = runTest {
    val viewModel = model(autoStart = false)
    testScheduler.runCurrent()
    coVerify(exactly = 0) { val _ = library.server(any()) }
      coVerify(exactly = 0) { val _ = library.list(any(), any(), any()) }
    viewModel.start(sub.url)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      assertEquals(sub.url, awaitState { !it.loading }.path)
      viewModel.start(null)
      testScheduler.runCurrent()
      coVerify(exactly = 0) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `legacy audio mapping starts at its parent directory`() = runTest {
    val viewModel = model(folderUrl = "${sub.url}/chapter.mp3")
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      assertEquals(sub.url, awaitState { !it.loading }.path)
      coVerify(exactly = 0) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `explicit directory with audio suffix opens the directory`() = runTest {
    assertAudioSuffixDirectory(WebDavBookSource.Mode.SingleBook, true)
  }

  @Test
  fun `legacy library root with audio suffix opens the directory`() = runTest {
    assertAudioSuffixDirectory(WebDavBookSource.Mode.LibraryRoot, null)
  }

  private suspend fun TestScope.assertAudioSuffixDirectory(
    mode: WebDavBookSource.Mode,
    isDirectory: Boolean?,
  ) {
    val folder = "$ROOT/collection.mp3"
    every { library.bookSources() } returns
      flowOf(listOf(WebDavBookSource(SERVER_ID, folder, "collection.mp3", mode, isDirectory = isDirectory)))
    coEvery { library.list(SERVER_ID, "$folder/", any()) } returns listOf(resource("$folder/child", "child"))
    val viewModel = model(folderUrl = folder)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      val state = awaitState { !it.loading }
      assertEquals(folder, state.path)
      assertEquals(listOf("$folder/child"), state.entries.map { it.url })
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "$folder/", any()) }
      coVerify(exactly = 0) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `legacy single book audio source starts at parent`() = runTest {
    val file = "${sub.url}/chapter.mp3"
    every { library.bookSources() } returns flowOf(listOf(WebDavBookSource(SERVER_ID, file, "chapter", WebDavBookSource.Mode.SingleBook)))
    val viewModel = model(folderUrl = file)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }.test {
      assertEquals(sub.url, awaitState { !it.loading }.path)
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `stop and restart pending child reloads child without old entries or late response`() = runTest {
    val oldResponse = CompletableDeferred<List<WebDavResource>>()
    var requests = 0
    coEvery { library.list(SERVER_ID, "${sub.url}/", any()) } coAnswers {
      if (++requests == 1) withContext(NonCancellable) { oldResponse.await() } else listOf(slow)
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      viewModel.open(awaitState { !it.loading }.entries.single())
      val loading = awaitState { it.loading && it.path == sub.url }
      assertTrue(loading.entries.isEmpty())
      testScheduler.runCurrent()
      viewModel.stop()
      assertTrue(states.value.entries.isEmpty())
      viewModel.start(null)
      val resumed = awaitState { !it.loading && it.path == sub.url }
      assertEquals(listOf(slow.url), resumed.entries.map { it.url })
      oldResponse.complete(listOf(resource("${sub.url}/obsolete", "obsolete")))
      testScheduler.runCurrent()
      assertEquals(listOf(slow.url), states.value.entries.map { it.url })
      coVerify(exactly = 2) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `stop and restart while server lookup is pending restarts initialization`() = runTest {
    val oldServer = CompletableDeferred<WebDavServer>()
    val server = WebDavServer(SERVER_ID, "NAS", ROOT, "reader", "encrypted")
    var requests = 0
    coEvery { library.server(SERVER_ID) } coAnswers {
      if (++requests == 1) withContext(NonCancellable) { oldServer.await() } else server
    }
    val viewModel = model(folderUrl = sub.url)
    testScheduler.runCurrent()
    viewModel.stop()
    viewModel.start(sub.url)
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      assertEquals(sub.url, awaitState { !it.loading }.path)
      oldServer.complete(server.copy(name = "obsolete"))
      testScheduler.runCurrent()
      assertEquals("NAS", states.value.serverName)
      coVerify(exactly = 2) { val _ = library.server(SERVER_ID) }
      coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "${sub.url}/", true) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `stop and restart completed child refreshes its remote listing`() = runTest {
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      viewModel.open(awaitState { !it.loading }.entries.single())
      val child = awaitState { !it.loading && it.path == sub.url }
      viewModel.stop()
      viewModel.start(null)
      testScheduler.runCurrent()
      assertEquals(child, states.value)
      coVerify(exactly = 2) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  private suspend fun TestScope.assertParentNavigationWins(fail: Boolean) {
    val response = CompletableDeferred<List<WebDavResource>>()
    var started = false
    coEvery { library.list(SERVER_ID, "${slow.url}/", any()) } coAnswers {
      started = true
      withContext(NonCancellable) { response.await() }
    }
    val viewModel = model()
    val states = backgroundScope.launchMolecule(RecompositionMode.Immediate) { viewModel.viewState() }
    states.test {
      val root = awaitState { !it.loading }
      viewModel.open(root.entries.single())
      val child = awaitState { !it.loading && it.path == sub.url }
      viewModel.open(child.entries.single())
      assertEquals(slow.url, awaitState { it.loading }.path)
      testScheduler.runCurrent()
      assertTrue(started, "The controlled child request must be pending before navigating up")
      try {
        viewModel.up()
        val parent = awaitState { !it.loading && it.path == sub.url }
        assertNull(parent.error)
        assertEquals(listOf(slow.url), parent.entries.map { it.url })

        if (fail) {
          response.completeExceptionally(IOException("validation stale listing failed"))
        } else {
          response.complete(listOf(resource("${slow.url}/obsolete", "obsolete")))
        }
        testScheduler.runCurrent()

        val latest = states.value
        assertEquals(sub.url, latest.path, "The old child response undid the later parent navigation")
        assertNull(latest.error, "The old child failure replaced a newer successful parent listing")
        assertFalse(latest.loading)
        assertEquals(listOf(slow.url), latest.entries.map { it.url })
        coVerify(exactly = 1) { val _ = library.list(SERVER_ID, "$ROOT/", any()) }
        coVerify(exactly = 2) { val _ = library.list(SERVER_ID, "${sub.url}/", any()) }
      } finally {
        response.complete(emptyList())
        testScheduler.runCurrent()
        cancelAndIgnoreRemainingEvents()
      }
    }
  }

  private fun TestScope.model(
    folderUrl: String? = null,
    autoStart: Boolean = true,
  ): WebDavBrowseViewModel {
    val dispatcher = StandardTestDispatcher(testScheduler)
    return WebDavBrowseViewModel(
      webDavLibrary = library,
      playback = playback,
      player = player,
      dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
      navigator = navigator,
      serverId = SERVER_ID,
      origin = Origin.Default,
    ).apply { if (autoStart) start(folderUrl) }
  }

  private fun resource(
    url: String,
    name: String,
  ): WebDavResource = WebDavResource(url, name, true, 0L, 0L)

  private suspend fun TurbineTestContext<WebDavBrowseViewState>.awaitState(
    predicate: (WebDavBrowseViewState) -> Boolean,
  ): WebDavBrowseViewState {
    var state = awaitItem()
    while (!predicate(state)) state = awaitItem()
    return state
  }

  private companion object {
    const val SERVER_ID = "navigation-regression"
    const val ROOT = "https://nas.example/dav/base"
  }
}
