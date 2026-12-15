package voice.features.cloudDrive

import androidx.test.ext.junit.runners.AndroidJUnit4
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.runner.RunWith
import voice.core.cloudDrive.CloudDriveAuthenticationException
import voice.core.cloudDrive.CloudDriveEntry
import voice.core.cloudDrive.CloudDriveLibrary
import voice.core.cloudDrive.CloudDrivePlayback
import voice.core.common.DispatcherProvider
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.playback.PlayerController
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(AndroidJUnit4::class)
class CloudDriveBrowseViewModelTest {
  private val library = mockk<CloudDriveLibrary>()
  private val playback = mockk<CloudDrivePlayback>()
  private val player = mockk<PlayerController>(relaxed = true)
  private val navigator = mockk<Navigator>(relaxed = true)
  private val root = CloudDriveEntry("0", "Quark", true)
  private val folder = CloudDriveEntry("folder", "Folder", true)
  private val audio2 = CloudDriveEntry("2", "Chapter 2.mp3", false)
  private val audio10 = CloudDriveEntry("10", "Chapter 10.mp3", false)
  private val bookId = BookId("cloud://quark/account/folder")
  private val book = mockk<Book> { every { id } returns bookId }

  init {
    coEvery { library.browse("account", any()) } returns listOf(folder, audio10, audio2)
    coEvery { library.mapFolder(any(), any()) } returns Unit
    every { library.mappings() } returns flowOf(emptyList())
    coEvery { playback.prepare(any(), any(), any(), any()) } returns book
  }

  private fun TestScope.model(
    folderId: String = "0",
    name: String = "Quark",
  ) = CloudDriveBrowseViewModel(
    library,
    playback,
    player,
    navigator,
    UnconfinedTestDispatcher(testScheduler).let { DispatcherProvider(it, it, it) },
    "account",
    Origin.Default,
  ).also { it.start(name, folderId) }

  @Test
  fun `empty directory can be mapped without scanning children`() = runTest {
    coEvery { library.browse("account", "0") } returns emptyList()
    val model = model()
    model.mapFolder()
    coVerify(exactly = 1) { library.mapFolder("account", root) }
    coVerify(exactly = 1) { val _ = library.browse(any(), any()) }
    coVerify(exactly = 0) { val _ = playback.prepare(any(), any(), any(), any()) }
    verify { navigator.setRoot(Destination.BookOverview) }
    model.stop()
  }

  @Test
  fun `mapping a populated directory does not list descendants`() = runTest {
    val model = model()
    model.mapFolder()
    coVerify(exactly = 1) { val _ = library.browse("account", "0") }
    coVerify(exactly = 0) { val _ = library.browse("account", "folder") }
    coVerify { library.mapFolder("account", root) }
    model.stop()
  }

  @Test
  fun `audio click prepares naturally sorted current listing then opens paused player`() = runTest {
    val model = model()
    model.open(audio10)
    coVerifyOrder {
      val _ = playback.prepare("account", root, listOf(folder, audio2, audio10), audio10)
      player.playBook(book, autoPlay = false)
      navigator.goTo(Destination.Playback(bookId))
    }
    coVerify(exactly = 0) { val _ = library.browse("account", "folder") }
    model.stop()
  }

  @Test
  fun `nested audio uses only its directory listing and never parent or sibling audio`() = runTest {
    val nested = CloudDriveEntry("nested", "Nested.mp3", false)
    coEvery { library.browse("account", "folder") } returns listOf(nested)
    val model = model()
    model.open(folder)
    model.open(nested)
    coVerify(exactly = 1) { val _ = playback.prepare("account", folder, listOf(nested), nested) }
    coVerify(exactly = 1) { val _ = playback.prepare(any(), any(), any(), any()) }
    model.stop()
  }

  @Test
  fun `mapped root is used and back walks one level before leaving`() = runTest {
    val child = CloudDriveEntry("child", "Child", true)
    coEvery { library.browse("account", "mapped") } returns listOf(child)
    val model = model("mapped", "Mapped")
    model.open(child)
    model.back()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(listOf("mapped"), awaitItem().path.map { it.id })
    }
    verify(exactly = 0) { navigator.goBack() }
    model.back()
    verify(exactly = 1) { navigator.goBack() }
    coVerify(exactly = 0) { val _ = library.browse("account", "0") }
  }

  @Test
  fun `null folderId uses provider rootFolderId`() = runTest {
    val baiduProvider = mockk<voice.core.cloudDrive.CloudDriveProvider> {
      every { id } returns "baidu"
      every { rootFolderId } returns "root"
    }
    every { library.providers } returns listOf(baiduProvider)
    coEvery { library.browse("baidu:1", "root") } returns emptyList()
    val model = CloudDriveBrowseViewModel(
      library,
      playback,
      player,
      navigator,
      UnconfinedTestDispatcher(testScheduler).let { DispatcherProvider(it, it, it) },
      "baidu:1",
      Origin.Default,
    )
    model.start("Baidu", null)
    coVerify(exactly = 1) { val _ = library.browse("baidu:1", "root") }
    model.stop()
  }

  @Test
  fun `cancelled mapping cannot navigate after an uncooperative commit`() = runTest {
    val commit = CompletableDeferred<Unit>()
    coEvery { library.mapFolder(any(), any()) } coAnswers { withContext(NonCancellable) { commit.await() } }
    val model = model()
    model.mapFolder()
    model.back()
    val _ = commit.complete(Unit)
    testScheduler.runCurrent()
    verify(exactly = 0) { navigator.setRoot(any()) }
  }

  @Test
  fun `cancelled preparation cannot start late playback or navigation`() = runTest {
    val prepared = CompletableDeferred<Book>()
    coEvery { playback.prepare(any(), any(), any(), any()) } coAnswers { withContext(NonCancellable) { prepared.await() } }
    val model = model()
    model.open(audio2)
    model.back()
    val _ = prepared.complete(book)
    testScheduler.runCurrent()
    coVerify(exactly = 0) { player.playBook(any(), any()) }
    verify(exactly = 0) { navigator.goTo(any()) }
    verify(exactly = 1) { navigator.goBack() }
  }

  @Test
  fun `leaving during player preparation prevents late navigation`() = runTest {
    val prepared = CompletableDeferred<Unit>()
    coEvery { player.playBook(any(), any()) } coAnswers { withContext(NonCancellable) { prepared.await() } }
    val model = model()
    model.open(audio2)
    model.stop()
    val _ = prepared.complete(Unit)
    testScheduler.runCurrent()
    verify(exactly = 0) { navigator.goTo(any()) }
    verify(exactly = 0) { navigator.goBack() }
    coVerify(exactly = 1) { player.playBook(any(), any()) }
  }

  @Test
  fun `slow handoff stays busy until player is ready and opens once`() = runTest {
    val ready = CompletableDeferred<Unit>()
    coEvery { player.playBook(any(), any()) } coAnswers { ready.await() }
    val model = model()
    model.open(audio2)
    model.open(audio10)
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(true, awaitItem().busy)
      verify(exactly = 0) { navigator.goTo(any()) }
      val _ = ready.complete(Unit)
      assertEquals(false, awaitItem().busy)
      verify(exactly = 1) { navigator.goTo(Destination.Playback(bookId)) }
      coVerify(exactly = 1) { player.playBook(book, autoPlay = false) }
    }
    model.stop()
  }

  @Test
  fun `manual refresh bypasses cache and late mapping lookup cannot restore stale entries`() = runTest {
    val oldMapping = CompletableDeferred<Unit>()
    val model = model()
    every { library.mappings() } returns flow {
      withContext(NonCancellable) { oldMapping.await() }
      emit(emptyList())
    } andThen flowOf(emptyList())
    coEvery { library.browse("account", "0", refresh = true) } returns listOf(audio2) andThen listOf(audio10)
    model.retry()
    model.retry()
    val _ = oldMapping.complete(Unit)
    testScheduler.runCurrent()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(listOf(audio10), awaitItem().entries)
    }
    coVerify(exactly = 2) { val _ = library.browse("account", "0", refresh = true) }
    model.stop()
  }

  @Test
  fun `back during child listing cancels late child results and returns parent`() = runTest {
    val response = CompletableDeferred<List<CloudDriveEntry>>()
    coEvery { library.browse("account", "folder") } coAnswers { withContext(NonCancellable) { response.await() } }
    val model = model()
    model.open(folder)
    model.back()
    val _ = response.complete(emptyList())
    testScheduler.runCurrent()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      val state = awaitItem()
      assertEquals(listOf(root), state.path)
      assertEquals(listOf(folder, audio2, audio10), state.entries)
    }
    verify(exactly = 0) { navigator.goBack() }
    model.stop()
  }

  @Test
  fun `failed directory preparation never takes over player`() = runTest {
    coEvery { playback.prepare(any(), any(), any(), any()) } throws java.io.IOException()
    val model = model()
    model.open(audio2)
    coVerify(exactly = 0) { player.playBook(any(), any()) }
    verify(exactly = 0) { navigator.goTo(any()) }
    verify(exactly = 0) { navigator.goBack() }
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(CloudDriveError.Network, awaitItem().error)
    }
    model.stop()
  }

  @Test
  fun `authentication failure cannot map and unrelated files cannot play`() = runTest {
    coEvery { library.browse(any(), any()) } throws CloudDriveAuthenticationException()
    val model = model()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) { model.viewState() }.test {
      assertEquals(CloudDriveError.Authentication, awaitItem().error)
    }
    model.mapFolder()
    model.open(CloudDriveEntry("cover", "cover.jpg", false))
    coVerify(exactly = 0) { library.mapFolder(any(), any()) }
    coVerify(exactly = 0) { val _ = playback.prepare(any(), any(), any(), any()) }
    model.stop()
  }
}
