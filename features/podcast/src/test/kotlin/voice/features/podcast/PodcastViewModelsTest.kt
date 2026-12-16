package voice.features.podcast

import android.app.Application
import android.net.Uri
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import voice.core.common.DispatcherProvider
import voice.core.data.BookId
import voice.core.online.OnlineUri
import voice.core.podcast.PODCAST_SOURCE
import voice.core.podcast.ParsedPodcastFeed
import voice.core.podcast.PodcastEpisode
import voice.core.podcast.PodcastFeed
import voice.core.podcast.PodcastFolder
import voice.core.podcast.PodcastFoldersState
import voice.core.podcast.PodcastIds
import voice.core.podcast.PodcastRepository
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.core.strings.R as StringsR

class PodcastViewModelsTest {

  private val dispatcher = StandardTestDispatcher()
  private val testScope = TestScope(dispatcher)
  private val dispatcherProvider = DispatcherProvider(
    main = dispatcher,
    io = dispatcher,
    mainImmediate = dispatcher,
  )

  private lateinit var application: Application
  private lateinit var gateway: FakePodcastGateway
  private lateinit var navigator: Navigator
  private val navigatedDestinations = mutableListOf<Destination>()

  @Before
  fun setUp() {
    Dispatchers.setMain(dispatcher)
    application = mockk(relaxed = true) {
      every { getString(any()) } returns "msg"
      every { getString(any(), *anyVararg()) } returns "msg"
    }
    gateway = FakePodcastGateway()
    navigatedDestinations.clear()
    navigator = mockk(relaxed = true) {
      every { goTo(capture(navigatedDestinations)) } just Runs
    }
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun searchImportEpisodesDialogPlayToggleAndUnsubscribeFlow() = testScope.runTest {
    val feedUrl = "https://example.com/gcores.xml"
    val feedId = PodcastIds.feedIdForUrl(feedUrl)
    val ep1 = PodcastEpisode(
      id = "ep1",
      title = "Episode One",
      description = "First show notes",
      audioUrl = "https://cdn.example.com/1.mp3",
      durationSeconds = 1200,
      order = 1,
    )
    val ep2 = PodcastEpisode(
      id = "ep2",
      title = "Episode Two",
      description = "Second show notes",
      audioUrl = "https://cdn.example.com/2.mp3",
      durationSeconds = 1800,
      order = 2,
    )
    gateway.previewByUrl[feedUrl] = ParsedPodcastFeed(
      feed = PodcastFeed(
        feedId = feedId,
        feedUrl = feedUrl,
        title = "Gcores Radio",
        author = "Gcores",
        episodeCount = 2,
      ),
      episodes = listOf(ep1, ep2),
    )

    val viewModel = PodcastSourcesViewModel(
      application = application,
      gateway = gateway,
      navigator = navigator,
      dispatcherProvider = dispatcherProvider,
    )

    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      assertEquals(0, awaitItem().feeds.size)

      // The only subscribe path left is the import sheet: the directory search
      // was removed with the duplicate episode dialog.
      viewModel.openImportUrlDialog()
      viewModel.onImportUrlInputChange(feedUrl)
      viewModel.confirmImportUrl()
      val afterSubscribe = awaitMatching { it.feeds.size == 1 }
      assertTrue(afterSubscribe.shelfFeedIds.isEmpty())
      // A subscription row is not a play button: importing must not start
      // playback or navigate anywhere.
      assertTrue(gateway.requestedStartAtCalls.isEmpty())
      assertTrue(navigatedDestinations.isEmpty())

      // Toggle disabled -> still subscribed, enabled=false
      viewModel.toggleFeedEnabled(feedId, false)
      val afterToggle = awaitMatching { it.feeds.firstOrNull()?.enabled == false }
      assertFalse(afterToggle.feeds.first().enabled)

      // Unsubscribe confirmation dialog
      val feed = afterToggle.feeds.first()
      viewModel.requestUnsubscribe(feed)
      val confirmDialogState = awaitMatching { it.pendingUnsubscribeFeed?.feedId == feed.feedId }
      assertEquals(feed.feedId, confirmDialogState.pendingUnsubscribeFeed?.feedId)
      viewModel.confirmUnsubscribe()
      val afterRemove = awaitMatching { it.pendingUnsubscribeFeed == null && it.feeds.isEmpty() }
      assertNull(afterRemove.pendingUnsubscribeFeed)
      assertEquals(0, afterRemove.feeds.size)

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun creatingAFolderSelectsItAndListsOnlyItsFeeds() = testScope.runTest {
    val viewModel = newViewModel()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      val initial = awaitItem()
      assertEquals(emptyList<PodcastFeed>(), initial.visibleFeeds)

      viewModel.openFolderEditor(null)
      val editorOpen = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("财经")
      viewModel.confirmFolderEditor()

      val created = awaitMatching { state ->
        state.folderEditor == null && state.folders.folders.any { it.name == "财经" }
      }
      val folderId = created.folders.folders.single { it.name == "财经" }.id
      assertEquals("a new folder becomes the active tab", folderId, created.selectedFolderId)

      // A feed moved into it leaves the uncategorised tab and appears in the folder.
      gateway.feedsState.value = listOf(
        PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
        PodcastFeed(feedId = "b", feedUrl = "https://example.com/b.xml", title = "B"),
      )
      viewModel.selectFolder(null)
      viewModel.toggleSelectionMode()
      viewModel.toggleFeedSelected("a")
      val _ = awaitMatching { it.selectedFeedIds == setOf("a") }
      viewModel.requestMoveSelected()
      val _ = awaitMatching { it.folderPicker != null }
      viewModel.confirmMoveFeed(folderId)

      val moved = awaitMatching { it.folders.feedFolders["a"] == folderId }
      assertEquals(listOf("b"), moved.visibleFeeds.map { it.feedId })
      viewModel.selectFolder(folderId)
      val insideFolder = awaitMatching { it.selectedFolderId == folderId }
      assertEquals(listOf("a"), insideFolder.visibleFeeds.map { it.feedId })

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun deletingAFolderKeepsItsFeedsAndFallsBackToUncategorised() = testScope.runTest {
    val viewModel = newViewModel()
    gateway.feedsState.value = listOf(
      PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
    )
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      awaitItem()

      viewModel.openFolderEditor(null)
      val _ = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("财经")
      viewModel.confirmFolderEditor()
      val created = awaitMatching { it.folders.folders.any { folder -> folder.name == "财经" } }
      val folder = created.folders.folders.single { it.name == "财经" }
      viewModel.toggleSelectionMode()
      viewModel.toggleFeedSelected("a")
      val _ = awaitMatching { it.selectedFeedIds == setOf("a") }
      viewModel.requestMoveSelected()
      val _ = awaitMatching { it.folderPicker != null }
      viewModel.confirmMoveFeed(folder.id)
      val _ = awaitMatching { it.folders.feedFolders["a"] == folder.id }

      viewModel.requestDeleteActiveFolder(folder.id)
      val _ = awaitMatching { it.pendingDeleteFolder != null }
      viewModel.confirmDeleteFolder()

      val afterDelete = awaitMatching { it.folders.folders.isEmpty() }
      // The subscription itself must survive: deleting a folder only regroups.
      assertEquals(1, afterDelete.feeds.size)
      assertEquals(listOf("a"), afterDelete.visibleFeeds.map { it.feedId })
      assertNull(afterDelete.selectedFolderId)

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun importUsesTheChosenFolder() = testScope.runTest {
    val viewModel = newViewModel()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      awaitItem()

      viewModel.openFolderEditor(null)
      val _ = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("财经")
      viewModel.confirmFolderEditor()
      val created = awaitMatching { it.folders.folders.any { folder -> folder.name == "财经" } }
      val folder = created.folders.folders.single { it.name == "财经" }

      viewModel.openImportUrlDialog()
      viewModel.pickImportFolder(folder.id)
      viewModel.onImportUrlInputChange("https://example.com/feed.xml")
      viewModel.confirmImportUrl()

      val imported = awaitMatching { it.feeds.isNotEmpty() && it.folderEditor == null }
      assertEquals(listOf(folder.id), gateway.importedFolderIds)
      assertEquals(folder.id, imported.folders.feedFolders[imported.feeds.single().feedId])

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun importFolderPickerKeepsTheImportSheetOpen() = testScope.runTest {
    val viewModel = newViewModel()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      awaitItem()

      viewModel.openFolderEditor(null)
      val _ = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("财经")
      viewModel.confirmFolderEditor()
      val created = awaitMatching { it.folders.folders.any { folder -> folder.name == "财经" } }
      val folder = created.folders.folders.single { it.name == "财经" }

      viewModel.openImportUrlDialog()
      val opened = awaitMatching { it.importUrlDialogOpen }
      assertFalse(opened.importFolderSheetOpen)

      // The folder list swaps pages inside the open sheet; the sheet itself never closes.
      viewModel.openImportFolderSheet()
      val picking = awaitMatching { it.importFolderSheetOpen }
      assertTrue(picking.importUrlDialogOpen)

      viewModel.pickImportFolder(folder.id)
      val picked = awaitMatching { !it.importFolderSheetOpen && it.importFolderId == folder.id }
      assertTrue(picked.importUrlDialogOpen)

      viewModel.openImportFolderSheet()
      val _ = awaitMatching { it.importFolderSheetOpen }
      viewModel.dismissImportFolderSheet()
      val back = awaitMatching { !it.importFolderSheetOpen }
      assertTrue(back.importUrlDialogOpen)

      viewModel.dismissImportUrlDialog()
      val closed = awaitMatching { !it.importUrlDialogOpen }
      assertFalse(closed.importFolderSheetOpen)

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun anInvalidFolderNameIsRejectedWithoutWriting() = testScope.runTest {
    val viewModel = newViewModel()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      awaitItem()

      viewModel.openFolderEditor(null)
      val _ = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("   ")
      viewModel.confirmFolderEditor()

      val rejected = awaitMatching { it.folderEditor?.error != null }
      assertTrue("a blank name must not create a folder", rejected.folders.folders.isEmpty())

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun aStaleSelectedFolderFallsBackToUncategorisedInsteadOfShowingNothing() = testScope.runTest {
    val viewModel = newViewModel()
    gateway.feedsState.value = listOf(
      PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
    )
    gateway.foldersState.value = PodcastFoldersState(
      folders = listOf(PodcastFolder(id = "gone", name = "已删除")),
      feedFolders = emptyMap(),
    )
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      awaitItem()
      viewModel.selectFolder("gone")
      val selected = awaitMatching { it.selectedFolderId == "gone" }
      // The folder still exists here, so its (empty) contents are the truth.
      assertEquals(emptyList<PodcastFeed>(), selected.visibleFeeds)

      // Once the folder disappears the selection is dangling: the list must not
      // stay blank, or the user sees an empty screen with no way back.
      gateway.foldersState.value = PodcastFoldersState()
      val recovered = awaitMatching { it.visibleFeeds.isNotEmpty() }
      assertNull(recovered.activeFolderId)
      assertEquals(listOf("a"), recovered.visibleFeeds.map { it.feedId })

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun batchSelectionMovesAndUnsubscribesThePickedFeedsOnly() = testScope.runTest {
    val viewModel = newViewModel()
    gateway.feedsState.value = listOf(
      PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
      PodcastFeed(feedId = "b", feedUrl = "https://example.com/b.xml", title = "B"),
      PodcastFeed(feedId = "c", feedUrl = "https://example.com/c.xml", title = "C"),
    )
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      val _ = awaitMatching { it.feeds.size == 3 }

      viewModel.openFolderEditor(null)
      val _ = awaitMatching { it.folderEditor != null }
      viewModel.onFolderNameChange("财经")
      viewModel.confirmFolderEditor()
      val created = awaitMatching { it.folders.folders.any { f -> f.name == "财经" } }
      val folder = created.folders.folders.single { it.name == "财经" }

      // Select two of the three feeds and move just those.
      viewModel.toggleSelectionMode()
      val selecting = awaitMatching { it.selectionMode }
      assertTrue(selecting.selectedFeedIds.isEmpty())
      viewModel.toggleFeedSelected("a")
      viewModel.toggleFeedSelected("b")
      val picked = awaitMatching { it.selectedFeedIds.size == 2 }
      assertEquals(setOf("a", "b"), picked.selectedFeedIds)

      viewModel.requestMoveSelected()
      val _ = awaitMatching { it.folderPicker != null }
      viewModel.confirmMoveFeed(folder.id)
      val moved = awaitMatching { it.folders.feedFolders.size == 2 }
      assertEquals(folder.id, moved.folders.feedFolders["a"])
      assertEquals(folder.id, moved.folders.feedFolders["b"])
      // The unpicked feed must stay where it was.
      assertNull(moved.folders.feedFolders["c"])

      // Batch unsubscribe removes only the selection.
      viewModel.toggleSelectionMode()
      viewModel.toggleFeedSelected("a")
      val _ = awaitMatching { it.selectedFeedIds == setOf("a") }
      viewModel.requestUnsubscribeSelected()
      val _ = awaitMatching { it.pendingBatchUnsubscribeCount == 1 }
      viewModel.confirmUnsubscribeSelected()
      val afterRemove = awaitMatching { it.feeds.none { feed -> feed.feedId == "a" } }
      assertEquals(listOf("b", "c"), afterRemove.feeds.map { it.feedId }.sorted())

      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun `batch unsubscribe continues after a failure and reports partial success`() = testScope.runTest {
    val viewModel = newViewModel()
    gateway.feedsState.value = listOf(
      PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
      PodcastFeed(feedId = "b", feedUrl = "https://example.com/b.xml", title = "B"),
      PodcastFeed(feedId = "c", feedUrl = "https://example.com/c.xml", title = "C"),
    )
    gateway.unsubscribeFailures += "b"
    every { application.getString(StringsR.string.podcast_batch_unsubscribe_partial, 2, 1) } returns "partial"
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      val _ = awaitMatching { it.feeds.size == 3 }
      viewModel.toggleSelectionMode()
      viewModel.toggleFeedSelected("a")
      viewModel.toggleFeedSelected("b")
      viewModel.toggleFeedSelected("c")
      val _ = awaitMatching { it.selectedFeedIds.size == 3 }
      viewModel.requestUnsubscribeSelected()
      val _ = awaitMatching { it.pendingBatchUnsubscribeCount == 3 }
      viewModel.confirmUnsubscribeSelected()
      val finished = awaitMatching {
        !it.unsubscribingSelected && it.snackbarMessage == "partial"
      }
      assertEquals(listOf("b"), finished.feeds.map { it.feedId })
      assertEquals("partial", finished.snackbarMessage)
      assertFalse(finished.selectionMode)
      assertTrue(finished.selectedFeedIds.isEmpty())
      cancelAndIgnoreRemainingEvents()
    }
  }

  @Test
  fun selectAllVisibleTogglesBetweenAllAndNone() = testScope.runTest {
    val viewModel = newViewModel()
    gateway.feedsState.value = listOf(
      PodcastFeed(feedId = "a", feedUrl = "https://example.com/a.xml", title = "A"),
      PodcastFeed(feedId = "b", feedUrl = "https://example.com/b.xml", title = "B"),
    )
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      viewModel.viewState()
    }.test {
      val initial = awaitMatching { it.feeds.size == 2 }
      viewModel.selectAllVisibleFeeds(initial.visibleFeeds.map { it.feedId })
      val all = awaitMatching { it.selectedFeedIds.size == 2 }
      assertEquals(setOf("a", "b"), all.selectedFeedIds)

      viewModel.selectAllVisibleFeeds(all.visibleFeeds.map { it.feedId })
      val cleared = awaitMatching { it.selectedFeedIds.isEmpty() }
      assertTrue(cleared.selectedFeedIds.isEmpty())

      cancelAndIgnoreRemainingEvents()
    }
  }

  private fun newViewModel(): PodcastSourcesViewModel {
    return PodcastSourcesViewModel(
      application = application,
      gateway = gateway,
      navigator = navigator,
      dispatcherProvider = dispatcherProvider,
    )
  }

  private suspend fun <T> ReceiveTurbine<T>.awaitMatching(predicate: (T) -> Boolean): T {
    while (true) {
      val item = awaitItem()
      if (predicate(item)) return item
    }
  }

  private class FakePodcastGateway : PodcastGateway {
    val feedsState = MutableStateFlow<List<PodcastFeed>>(emptyList())
    override val feedsFlow: Flow<List<PodcastFeed>> = feedsState
    val foldersState = MutableStateFlow(PodcastFoldersState())
    override val foldersFlow: Flow<PodcastFoldersState> = foldersState
    override val episodesMapFlow = MutableStateFlow<Map<String, List<PodcastEpisode>>>(emptyMap())
    val shelfState = MutableStateFlow<Set<String>>(emptySet())
    override val shelfFeedIdsFlow: Flow<Set<String>> = shelfState

    val previewByUrl = mutableMapOf<String, ParsedPodcastFeed>()
    val requestedStartAtCalls = mutableListOf<Pair<String, String>>()
    val playedBookIds = mutableListOf<BookId>()
    val importedFolderIds = mutableListOf<String?>()
    val unsubscribeFailures = mutableSetOf<String>()

    override suspend fun createFolder(name: String): String {
      val id = "folder-${foldersState.value.folders.size + 1}"
      foldersState.value = foldersState.value.copy(
        folders = foldersState.value.folders + PodcastFolder(id = id, name = name),
      )
      return id
    }

    override suspend fun renameFolder(
      folderId: String,
      name: String,
    ): Boolean {
      if (foldersState.value.folders.none { it.id == folderId }) return false
      foldersState.value = foldersState.value.copy(
        folders = foldersState.value.folders.map { if (it.id == folderId) it.copy(name = name) else it },
      )
      return true
    }

    override suspend fun deleteFolders(folderIds: Collection<String>): Int {
      val before = foldersState.value.folders.size
      foldersState.value = foldersState.value.copy(
        folders = foldersState.value.folders.filterNot { it.id in folderIds },
        feedFolders = foldersState.value.feedFolders.filterValues { it !in folderIds },
      )
      return before - foldersState.value.folders.size
    }

    override suspend fun moveFeedsToFolder(
      feedIds: Collection<String>,
      folderId: String?,
    ): Boolean {
      val next = if (folderId == null) {
        foldersState.value.feedFolders - feedIds.toSet()
      } else {
        foldersState.value.feedFolders + feedIds.associateWith { folderId }
      }
      foldersState.value = foldersState.value.copy(feedFolders = next)
      return true
    }

    override suspend fun feed(feedId: String): PodcastFeed? = feedsState.value.firstOrNull { it.feedId == feedId }

    override suspend fun episodes(feedId: String): List<PodcastEpisode> = episodesMapFlow.value[feedId].orEmpty()

    override suspend fun previewFeed(url: String): ParsedPodcastFeed {
      return previewByUrl[url] ?: ParsedPodcastFeed(
        feed = PodcastFeed(
          feedId = PodcastIds.feedIdForUrl(url),
          feedUrl = url,
          title = "Feed $url",
          episodeCount = 1,
        ),
        episodes = listOf(
          PodcastEpisode(
            id = "ep1",
            title = "Episode 1",
            audioUrl = "https://cdn.example.com/ep1.mp3",
            durationSeconds = 60,
            order = 1,
          ),
        ),
      )
    }

    override suspend fun subscribeUrl(
      url: String,
      addToShelf: Boolean,
      folderId: String?,
    ): ParsedPodcastFeed {
      val parsed = previewFeed(url)
      feedsState.value = listOf(parsed.feed) + feedsState.value.filterNot { it.feedId == parsed.feed.feedId }
      episodesMapFlow.value = episodesMapFlow.value + (parsed.feed.feedId to parsed.episodes)
      if (folderId != null) {
        foldersState.value = foldersState.value.copy(
          feedFolders = foldersState.value.feedFolders + (parsed.feed.feedId to folderId),
        )
      }
      if (addToShelf) {
        shelfState.value = shelfState.value + parsed.feed.feedId
      }
      return parsed
    }

    override suspend fun importFromUrl(
      url: String,
      addToShelf: Boolean,
      folderId: String?,
    ): PodcastRepository.ImportFromFileResult {
      importedFolderIds += folderId
      val parsed = subscribeUrl(url, addToShelf, folderId)
      return PodcastRepository.ImportFromFileResult.SingleFeed(parsed)
    }

    override suspend fun importFromUri(
      uri: Uri,
      addToShelf: Boolean,
      folderId: String?,
    ): PodcastRepository.ImportFromFileResult {
      error("Not used in this test")
    }

    override suspend fun refreshFeed(feedId: String): ParsedPodcastFeed {
      val feed = feed(feedId) ?: error("Missing feed")
      return ParsedPodcastFeed(feed, episodes(feedId))
    }

    override suspend fun setFeedEnabled(
      feedId: String,
      enabled: Boolean,
    ) {
      feedsState.value = feedsState.value.map { if (it.feedId == feedId) it.copy(enabled = enabled) else it }
    }

    override suspend fun setSortNewestFirst(
      feedId: String,
      newestFirst: Boolean,
    ) {
      feedsState.value = feedsState.value.map { if (it.feedId == feedId) it.copy(sortNewestFirst = newestFirst) else it }
    }

    override suspend fun addToShelf(feedId: String) {
      shelfState.value = shelfState.value + feedId
    }

    override suspend fun removeFromShelf(feedId: String) {
      shelfState.value = shelfState.value - feedId
    }

    override suspend fun unsubscribe(
      feedId: String,
      removeFromShelf: Boolean,
    ) {
      if (feedId in unsubscribeFailures) error("Could not remove $feedId")
      feedsState.value = feedsState.value.filterNot { it.feedId == feedId }
      episodesMapFlow.value = episodesMapFlow.value - feedId
      if (removeFromShelf) {
        shelfState.value = shelfState.value - feedId
      }
    }

    override suspend fun startPlayback(
      feedId: String,
      startEpisodeId: String?,
      autoPlay: Boolean,
    ): BookId? {
      if (feed(feedId) == null) return null
      if (startEpisodeId != null) {
        requestedStartAtCalls += feedId to startEpisodeId
      }
      val bookId = BookId(OnlineUri.buildBookUri(PODCAST_SOURCE, feedId))
      playedBookIds += bookId
      return bookId
    }
  }
}
