package voice.features.webdav

import androidx.compose.runtime.mutableStateOf
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.TurbineTestContext
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.normalizeRemoteUrl
import voice.core.playback.PlayerController
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavPlayback
import voice.core.webdav.WebDavResource
import voice.core.webdav.WebDavServer
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavBrowseViewModelTest {
  private val path = "https://nas.example/dav/History%20%E4%B8%AD%E6%96%87"
  private val library = mockk<WebDavLibrary> {
    every { bookSources() } returns flowOf(emptyList())
  }
  private val playback = mockk<WebDavPlayback>()
  private val player = mockk<PlayerController>(relaxed = true)
  private val navigator = mockk<Navigator>(relaxed = true)

  init {
    every { library.bookSources() } returns flowOf(emptyList())
    coEvery { library.server("nas") } returns WebDavServer("nas", "NAS", path, "user", "secret")
    coEvery { library.list("nas", any(), any()) } returns emptyList()
    coEvery { library.mapFolder(any(), any(), any()) } returns Unit
  }

  @Test
  fun `mapping saves only the directory without relisting or preparing playback`() = runTest {
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val _ = awaitState { !it.loading }
      model.mapFolder()
      testScheduler.runCurrent()
      coVerifyOrder {
        library.mapFolder("nas", path, "History 中文")
        navigator.setRoot(Destination.BookOverview)
      }
      coVerify(exactly = 1) { val _ = library.list("nas", "$path/", any()) }
      coVerify(exactly = 0) { val _ = playback.prepare(any(), any(), any(), any(), any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `repeated mapping clicks and path changes are ignored during commit`() = runTest {
    val saved = CompletableDeferred<Unit>()
    coEvery { library.mapFolder(any(), any(), any()) } coAnswers { saved.await() }
    val model = model(UnconfinedTestDispatcher(testScheduler), Origin.Onboarding)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val _ = awaitState { !it.loading }
      model.mapFolder()
      assertTrue(awaitState { it.importing }.importing)
      repeat(3) { model.mapFolder() }
      model.up()
      model.load("$path/Other")
      saved.complete(Unit)
      testScheduler.runCurrent()
      assertEquals(path, awaitState { !it.importing }.path)
      coVerify(exactly = 1) { library.mapFolder("nas", path, "History 中文") }
      coVerify(exactly = 1) { val _ = library.list(any(), any(), any()) }
      verify(exactly = 1) { navigator.setRoot(Destination.OnboardingCompletion) }
    }
  }

  @Test
  fun `back during a non cancellable mapping commit suppresses late navigation`() = runTest {
    val saved = CompletableDeferred<Unit>()
    coEvery { library.mapFolder(any(), any(), any()) } coAnswers { withContext(NonCancellable) { saved.await() } }
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val _ = awaitState { !it.loading }
      model.mapFolder()
      val _ = awaitState { it.importing }
      model.back()
      val _ = awaitState { !it.importing }
      saved.complete(Unit)
      testScheduler.runCurrent()
      expectNoEvents()
      verify(exactly = 1) { navigator.goBack() }
      verify(exactly = 0) { navigator.setRoot(any()) }
    }
  }

  @Test
  fun `disposing browse lifecycle suppresses late mapping navigation`() = runTest {
    val visible = mutableStateOf(true)
    val saved = CompletableDeferred<Unit>()
    coEvery { library.mapFolder(any(), any(), any()) } coAnswers { withContext(NonCancellable) { saved.await() } }
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      if (visible.value) WebDavBrowseImportLifecycle(model)
      model.viewState()
    }.test {
      val _ = awaitState { !it.loading }
      model.mapFolder()
      val _ = awaitState { it.importing }
      visible.value = false
      testScheduler.runCurrent()
      val _ = awaitState { !it.importing }
      saved.complete(Unit)
      testScheduler.runCurrent()
      expectNoEvents()
      verify(exactly = 0) { navigator.setRoot(any()) }
    }
  }

  @Test
  fun `mapping failure shows error without navigating`() = runTest {
    coEvery { library.mapFolder(any(), any(), any()) } throws IOException("Cannot save mapping")
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val _ = awaitState { !it.loading }
      model.mapFolder()
      val _ = awaitState { it.error == WebDavBrowseError.Generic && !it.importing }
      verify(exactly = 0) { navigator.setRoot(any()) }
      coVerify(exactly = 1) { val _ = library.list(any(), any(), any()) }
    }
  }

  @Test
  fun `loading cannot map a directory`() = runTest {
    val listing = CompletableDeferred<List<WebDavResource>>()
    coEvery { library.list("nas", "$path/", any()) } coAnswers { listing.await() }
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertTrue(awaitItem().loading)
      model.mapFolder()
      coVerify(exactly = 0) { library.mapFolder(any(), any(), any()) }
      listing.complete(emptyList())
      val _ = awaitState { !it.loading }
    }
  }

  @Test
  fun `audio prepares displayed resources and opens paused playback without another listing`() = runTest {
    val audio = WebDavResource("$path/2.mp3", "2.mp3", false, 42L, 123L)
    val lyrics = WebDavResource("$path/2.lrc", "2.lrc", false, 10L, 123L)
    val cover = WebDavResource("$path/2.JPG", "2.JPG", false, 100L, 123L)
    val text = WebDavResource("$path/readme.txt", "readme.txt", false, 20L, 123L)
    val folder = WebDavResource("$path/sub", "sub", true, 0L, 0L)
    val resources = listOf(folder, cover, lyrics, audio, text)
    coEvery { library.list("nas", "$path/", any()) } returns resources.reversed()
    val expectedId = BookId(path)
    val book = mockk<Book> { every { id } returns expectedId }
    coEvery { playback.prepare("nas", path, "History 中文", resources, audio.url) } returns book
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val state = awaitState { !it.loading }
      assertEquals(listOf("sub", "2.mp3"), state.entries.map { it.name })
      val displayedAudio = state.entries.single { it.url == audio.url }
      assertTrue(displayedAudio.hasLyrics)
      assertTrue(displayedAudio.hasCover)
      model.open(displayedAudio)
      testScheduler.runCurrent()
      coVerifyOrder {
        val _ = playback.prepare("nas", path, "History 中文", resources, audio.url)
        player.playBook(book, autoPlay = false)
        navigator.goTo(Destination.Playback(expectedId, initialChapter = ChapterId(normalizeRemoteUrl(audio.url))))
      }
      coVerify(exactly = 1) { val _ = library.list(any(), any(), any()) }
      coVerify(exactly = 0) { library.mapFolder(any(), any(), any()) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `reentering the retained browse screen refreshes the remote listing`() = runTest {
    fun listing(name: String) = listOf(WebDavResource("$path/$name", name, false, 42L, 123L))
    coEvery { library.list("nas", "$path/", true) } returns listing("old.mp3") andThen listing("new.mp3")
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals("old.mp3", awaitState { !it.loading }.entries.single().name)
      model.stop()
      model.start(null)
      assertEquals("new.mp3", awaitState { !it.loading }.entries.single().name)
      coVerify(exactly = 2) { val _ = library.list("nas", "$path/", refresh = true) }
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `back during preparation prevents late playback and navigation`() = runTest {
    val audio = WebDavResource("$path/2.mp3", "2.mp3", false, 42L, 123L)
    coEvery { library.list("nas", "$path/", any()) } returns listOf(audio)
    val prepared = CompletableDeferred<Book>()
    coEvery { playback.prepare(any(), any(), any(), any(), any()) } coAnswers {
      withContext(NonCancellable) { prepared.await() }
    }
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      model.open(awaitState { !it.loading }.entries.single())
      val _ = awaitState { it.importing }
      model.back()
      val _ = awaitState { !it.importing }
      prepared.complete(mockk())
      testScheduler.runCurrent()
      expectNoEvents()
      coVerify(exactly = 0) { player.playBook(any(), any()) }
      verify(exactly = 0) { navigator.goTo(any()) }
      verify(exactly = 1) { navigator.goBack() }
    }
  }

  @Test
  fun `duplicate folders and audio have one row per normalized url`() = runTest {
    val audio = WebDavResource("$path/2.mp3", "2.mp3", false, 42L, 123L)
    val folder = WebDavResource("$path/sub", "sub", true, 0L, 0L)
    coEvery { library.list("nas", "$path/", true) } returns listOf(audio, folder, audio, folder.copy(url = "$path/sub/"))
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(listOf(folder.url, audio.url), awaitState { !it.loading }.entries.map { it.url })
    }
  }

  @Test
  fun `retry after server and source lookup failures opens original mounted path`() = runTest {
    val server = WebDavServer("nas", "NAS", path, "user", "secret")
    coEvery { library.server("nas") } throws IOException() andThen server
    every { library.bookSources() } throws IOException() andThen flowOf(emptyList())
    val model = model(UnconfinedTestDispatcher(testScheduler), folderUrl = "$path/sub")
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val _ = awaitState { it.error == WebDavBrowseError.Generic }
      model.retry()
      val _ = awaitState { it.serverName == "NAS" && it.error == WebDavBrowseError.Generic }
      model.retry()
      assertEquals("$path/sub", awaitState { !it.loading && it.error == null }.path)
      coVerify(exactly = 1) { val _ = library.list("nas", "$path/sub/", true) }
      coVerify(exactly = 0) { val _ = library.list("nas", "$path/", any()) }
    }
  }

  @Test
  fun `slow player handoff signals the selected chapter before navigation`() = runTest {
    val audio = WebDavResource("$path/2.mp3", "2.mp3", false, 42L, 123L)
    val expectedId = BookId(audio.url)
    val book = mockk<Book> { every { id } returns expectedId }
    val ready = CompletableDeferred<Unit>()
    coEvery { library.list("nas", "$path/", true) } returns listOf(audio)
    coEvery { playback.prepare(any(), any(), any(), any(), any()) } returns book
    coEvery { player.playBook(any(), any()) } coAnswers { ready.await() }
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      model.open(awaitState { !it.loading }.entries.single())
      val _ = awaitState { it.importing }
      verify(exactly = 0) { navigator.goTo(any()) }
      val _ = ready.complete(Unit)
      val _ = awaitState { !it.importing }
      verify(exactly = 1) {
        navigator.goTo(
          match {
            it is Destination.Playback && it.bookId == expectedId &&
              it.initialChapter == ChapterId(audio.url) && it.preparation?.isCompleted == true
          },
        )
      }
    }
  }

  @Test
  fun `non audio and stale entries cannot prepare playback`() = runTest {
    coEvery { library.list("nas", "$path/", any()) } returns listOf(WebDavResource("$path/notes.txt", "notes.txt", false, 0L, 0L))
    val model = model(UnconfinedTestDispatcher(testScheduler))
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val state = awaitState { !it.loading }
      assertEquals(emptyList(), state.entries)
      model.open(WebDavBrowseViewState.WebDavEntry("$path/stale.mp3", "stale.mp3", false))
      coVerify(exactly = 0) { val _ = playback.prepare(any(), any(), any(), any(), any()) }
      coVerify(exactly = 0) { player.playBook(any(), any()) }
    }
  }

  @Test
  fun `browse title decodes non ascii folder segments`() {
    assertEquals(
      "History 中文",
      browseTitle("https://nas.example/dav/History%20%E4%B8%AD%E6%96%87", "NAS"),
    )
    assertEquals("NAS", browseTitle("", "NAS"))
    assertEquals("NAS", browseTitle("   ", "NAS"))
    assertEquals("NAS", browseTitle("https://nas.example/dav", "NAS", isRoot = true))
  }

  @Test
  fun `browse title keeps a literal plus instead of decoding it as a space`() {
    assertEquals(
      "Book+Notes",
      browseTitle("https://nas.example/dav/Book+Notes", "NAS"),
    )
  }

  private fun model(
    dispatcher: CoroutineDispatcher,
    origin: Origin = Origin.Default,
    folderUrl: String? = null,
  ) = WebDavBrowseViewModel(
    webDavLibrary = library,
    playback = playback,
    player = player,
    dispatcherProvider = DispatcherProvider(dispatcher, dispatcher, dispatcher),
    navigator = navigator,
    serverId = "nas",
    origin = origin,
  ).apply { start(folderUrl) }

  private suspend fun TurbineTestContext<WebDavBrowseViewState>.awaitState(
    predicate: (WebDavBrowseViewState) -> Boolean,
  ): WebDavBrowseViewState {
    var state = awaitItem()
    while (!predicate(state)) state = awaitItem()
    return state
  }
}
