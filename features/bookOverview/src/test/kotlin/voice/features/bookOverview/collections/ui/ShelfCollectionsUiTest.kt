package voice.features.bookOverview.collections.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import voice.core.cloudDrive.CloudDriveEntry
import voice.core.cloudDrive.CloudDriveMapping
import voice.core.data.BookId
import voice.features.bookOverview.collections.model.ShelfCollection
import voice.features.bookOverview.collections.model.ShelfCollectionsState
import voice.features.bookOverview.collections.model.ShelfCollectionsStore
import voice.features.bookOverview.collections.model.ShelfTile
import voice.features.bookOverview.collections.model.tileKey
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShelfCollectionsUiTest {
  private val first = BookId("first")
  private val second = BookId("second")
  private val folder = ShelfCollection("folder", "History")
  private val cloud = CloudDriveMapping("quark:user", "quark", CloudDriveEntry("one", "yousheng", true))

  @Test
  fun `batch actions explain missing folders instead of opening an empty picker`() = runTest {
    val snapshot = MutableStateFlow(ShelfCollectionsState())
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchImport()
    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.ImportTarget, FolderActionEmpty.NoFolders),
      ui.dialog,
    )
    ui.dismiss()
    ui.startBatchExport()
    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.ExportSource, FolderActionEmpty.NoFolders),
      ui.dialog,
    )
    ui.dismiss()
    ui.startBatchMove()
    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.MoveSource, FolderActionEmpty.NoFolders),
      ui.dialog,
    )
    ui.dismiss()
    ui.startMerge()
    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.MergeSources, FolderActionEmpty.NoFolders),
      ui.dialog,
    )
    ui.dismiss()
    ui.manageFolders()
    assertEquals(FolderDialog.EmptyAction(null, FolderActionEmpty.NoFolders), ui.dialog)
  }

  @Test
  fun `merge explains that a second folder is required`() = runTest {
    val snapshot = MutableStateFlow(ShelfCollectionsState(collections = listOf(folder)))
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startMerge()

    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.MergeSources, FolderActionEmpty.NeedTwoFolders),
      ui.dialog,
    )
  }

  @Test
  fun `empty export source explains that there are no books`() = runTest {
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(collections = listOf(folder), bookFolders = emptyMap()),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchExport()
    runCurrent()
    ui.pickFolder(folder.id, setOf(first))

    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.ExportSource, FolderActionEmpty.EmptyFolder),
      ui.dialog,
    )
  }

  @Test
  fun `empty move source explains that there are no books`() = runTest {
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(collections = listOf(folder), bookFolders = emptyMap()),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchMove()
    runCurrent()
    ui.pickFolder(folder.id, setOf(first))

    assertEquals(
      FolderDialog.EmptyAction(FolderPickPurpose.MoveSource, FolderActionEmpty.EmptyFolder),
      ui.dialog,
    )
  }

  @Test
  fun `create folder hint is shown only after loading and acknowledgement persists`() = runTest {
    val snapshot = MutableStateFlow(ShelfCollectionsState())
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
      coEvery { markCreateFolderHintShown() } coAnswers {
        snapshot.value = snapshot.value.copy(createFolderHintShown = true)
      }
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)

    assertTrue(ui.loading)
    assertFalse(ui.showCreateFolderHint)
    runCurrent()

    assertTrue(ui.showCreateFolderHint)
    coVerify(exactly = 0) { store.markCreateFolderHintShown() }
    ui.acknowledgeCreateFolderHint()
    ui.acknowledgeCreateFolderHint()
    coVerify(exactly = 1) { store.markCreateFolderHintShown() }
    ui.create()
    assertFalse(ui.showCreateFolderHint)
    assertIs<FolderDialog.Editor>(ui.dialog)
  }

  @Test
  fun `load failures are contained and retry restores the folder state`() = runTest {
    var attempts = 0
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns flow {
        if (attempts++ == 0) throw IOException("unavailable")
        emit(ShelfCollectionsState(collections = listOf(folder)))
      }
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    assertTrue(ui.loadFailed)
    assertFalse(ui.loading)
    ui.create()
    assertNull(ui.dialog)

    ui.reload()
    runCurrent()
    assertFalse(ui.loadFailed)
    assertEquals(listOf(folder), ui.state.collections)
    ui.create()
    assertIs<FolderDialog.Editor>(ui.dialog)
  }

  @Test
  fun `dragging books changes only different memberships and announces the destination`() = runTest {
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(listOf(folder), mapOf(first.value to folder.id)),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
      coEvery { moveAll(any(), any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    ui.moveBooks(setOf(first, second), folder.id)
    runCurrent()

    coVerify(exactly = 1) { store.moveAll(setOf(second), folder.id) }
    assertNull(ui.dialog)
    assertEquals(ShelfCollectionMessage.Moved(1, folder.name), ui.message)
    assertFalse(ui.busy)
  }

  @Test
  fun `a repeated tap while saving does not start a second write or close the dialog`() = runTest {
    val gate = CompletableDeferred<Unit>()
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState())
      coEvery { save(any(), any(), any(), any()) } coAnswers { gate.await() }
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    ui.create()
    ui.save(null, "  History  ", null, false)
    runCurrent()
    assertTrue(ui.busy)
    ui.dismiss()
    ui.save(null, "Other", null, false)
    assertIs<FolderDialog.Editor>(ui.dialog)

    gate.complete(Unit)
    runCurrent()
    coVerify(exactly = 1) { store.save(null, "  History  ", null, false) }
    assertNull(ui.dialog)
    assertEquals(ShelfCollectionMessage.Saved, ui.message)
  }

  @Test
  fun `a failed move reports the error and never claims success`() = runTest {
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
      coEvery { moveAll(any(), any()) } throws IOException("full")
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    ui.moveBooks(setOf(first, second), folder.id)
    runCurrent()
    assertTrue(ui.failed)
    assertEquals(ShelfCollectionFailure.Storage, ui.failure)
    assertFalse(ui.busy)
    assertIs<FolderDialog.Error>(ui.dialog)
    assertNull(ui.message)

    coEvery { store.moveAll(any(), any()) } returns Unit
    ui.dismiss()
    ui.moveBooks(setOf(first, second), folder.id)
    runCurrent()
    assertFalse(ui.failed)
    assertNull(ui.dialog)
  }

  @Test
  fun `an action while the folders are still loading answers instead of being dropped`() = runTest {
    // no emission: the state never arrives, so the ui keeps loading
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableSharedFlow()
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    assertTrue(ui.loading)

    ui.edit(folder)
    runCurrent()

    assertEquals(ShelfCollectionMessage.NotReady, ui.message)
    assertNull(ui.dialog)
    assertFalse(ui.busy)
  }

  @Test
  fun `a rejected name reads as a name problem and not as a storage failure`() = runTest {
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
      coEvery { save(any(), any(), any(), any()) } throws IllegalArgumentException("already exists")
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.save(null, "History", null, false)
    runCurrent()

    assertEquals(ShelfCollectionFailure.Invalid, ui.failure)
    assertFalse(ui.busy)
  }

  @Test
  fun `batch folder deletion removes the selection in one write and leaves the folder view`() = runTest {
    val other = ShelfCollection("other", "Science")
    val active = mutableStateOf<String?>(other.id)
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder, other)))
      coEvery { deleteAll(any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, active, backgroundScope)
    runCurrent()

    ui.manageFolders()
    assertIs<FolderDialog.DeleteMany>(ui.dialog)
    ui.selectAllFoldersForDeletion()
    ui.confirmSelectedFolderDeletion()
    assertTrue((ui.dialog as FolderDialog.DeleteMany).confirming)
    ui.deleteSelectedFolders()
    runCurrent()

    coVerify(exactly = 1) { store.deleteAll(setOf(folder.id, other.id)) }
    assertNull(active.value)
    assertEquals(ShelfCollectionMessage.Removed(folders = 2, clouds = 0), ui.message)
    assertFalse(ui.busy)
  }

  @Test
  fun `an open folder that disappears returns to the shelf root`() = runTest {
    val snapshot = MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    val active = mutableStateOf<String?>(folder.id)
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, active, backgroundScope)
    runCurrent()
    assertEquals(folder, ui.activeFolder)

    snapshot.value = ShelfCollectionsState()
    runCurrent()
    assertNull(active.value)
    assertNull(ui.activeFolder)
  }

  @Test
  fun `moving a folder leaves memberships of books that left the shelf behind`() = runTest {
    val from = ShelfCollection("from", "From")
    val to = ShelfCollection("to", "To")
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(
        collections = listOf(from, to),
        bookFolders = mapOf("ghost" to from.id, "real" to from.id),
      ),
    )
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchMove()
    ui.pickFolder(from.id)
    // only the book that is still on the shelf is known to the screen
    ui.pickFolder(to.id, knownBooks = setOf(BookId("real")))
    runCurrent()

    coVerify { store.moveAll(setOf(BookId("real")), to.id) }
    assertEquals(ShelfCollectionMessage.Moved(1, "To"), ui.message)
  }

  @Test
  fun `dialogs targeting a folder close when it disappears but folder creation stays open`() = runTest {
    val other = ShelfCollection("other", "Science")
    val snapshot = MutableStateFlow(ShelfCollectionsState(listOf(folder, other)))
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.edit(folder)
    assertIs<FolderDialog.Editor>(ui.dialog)
    snapshot.value = ShelfCollectionsState(listOf(other))
    runCurrent()
    assertNull(ui.dialog)

    ui.addBooks(other)
    assertIs<FolderDialog.AddBooks>(ui.dialog)
    snapshot.value = ShelfCollectionsState()
    runCurrent()
    assertNull(ui.dialog)

    snapshot.value = ShelfCollectionsState(
      listOf(other),
      bookFolders = mapOf(first.value to other.id),
    )
    runCurrent()
    ui.startBatchExport()
    ui.pickFolder(other.id)
    assertIs<FolderDialog.ExportBooks>(ui.dialog)
    snapshot.value = ShelfCollectionsState()
    runCurrent()
    assertNull(ui.dialog)

    ui.create()
    snapshot.value = ShelfCollectionsState(createFolderHintShown = true)
    runCurrent()
    assertEquals(FolderDialog.Editor(null), ui.dialog)
  }

  @Test
  fun `restored dialog for a folder missing from the loaded state is cleared`() = runTest {
    val snapshot = MutableStateFlow(ShelfCollectionsState())
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val restoredDialog = mutableStateOf<FolderDialog?>(FolderDialog.Editor(folder))
    val active = mutableStateOf<String?>(folder.id)
    val ui = ShelfCollectionsUi(store, active, backgroundScope, restoredDialog)

    assertIs<FolderDialog.Editor>(ui.dialog)
    runCurrent()

    assertNull(ui.dialog)
    assertNull(ui.activeFolder)
  }

  @Test
  fun `batch deletion prunes external removals and abandons an empty confirmation`() = runTest {
    val other = ShelfCollection("other", "Science")
    val third = ShelfCollection("third", "Mystery")
    val snapshot = MutableStateFlow(ShelfCollectionsState(listOf(folder, other, third)))
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.manageFolders()
    ui.selectFolderForDeletion(folder.id, selected = true)
    ui.selectFolderForDeletion(other.id, selected = true)
    ui.confirmSelectedFolderDeletion()
    assertTrue((ui.dialog as FolderDialog.DeleteMany).confirming)

    snapshot.value = ShelfCollectionsState(listOf(other, third))
    runCurrent()
    val remainingSelection = assertIs<FolderDialog.DeleteMany>(ui.dialog)
    assertEquals(setOf(other.id), remainingSelection.selectedIds)
    assertTrue(remainingSelection.confirming)

    snapshot.value = ShelfCollectionsState(listOf(third))
    runCurrent()
    val emptySelection = assertIs<FolderDialog.DeleteMany>(ui.dialog)
    assertEquals(emptySet(), emptySelection.selectedIds)
    assertFalse(emptySelection.confirming)

    ui.selectFolderForDeletion(third.id, selected = true)
    ui.confirmSelectedFolderDeletion()
    snapshot.value = ShelfCollectionsState()
    runCurrent()
    assertNull(ui.dialog)
  }

  @Test
  fun `dangling memberships already shown on the main shelf do not trigger a move`() = runTest {
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(bookFolders = mapOf(first.value to "deleted")))
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()
    ui.moveBooks(setOf(first), null)
    assertNull(ui.dialog)
    assertNull(ui.message)
    coVerify(exactly = 0) { store.moveAll(any(), any()) }
  }

  @Test
  fun `merging keeps the chosen folder and dissolves the others in one write`() = runTest {
    val other = ShelfCollection("other", "Science")
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder, other)))
      coEvery { merge(any(), any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startMerge()
    ui.pickFolder(folder.id)
    ui.pickFolder(other.id)
    ui.pickFolder(other.id)
    assertEquals(setOf(folder.id), assertIs<FolderDialog.PickFolders>(ui.dialog).sources)

    ui.pickFolder(other.id)
    ui.openMergeTargets()
    assertEquals(FolderPickPurpose.MergeTarget, assertIs<FolderDialog.PickFolders>(ui.dialog).purpose)
    ui.pickFolder(other.id)
    val confirmation = assertIs<FolderDialog.ConfirmMerge>(ui.dialog)
    assertEquals(other.id, confirmation.targetId)

    ui.confirmMerge()
    runCurrent()

    coVerify(exactly = 1) { store.merge(setOf(folder.id), other.id) }
    assertEquals(ShelfCollectionMessage.Merged(1), ui.message)
    assertNull(ui.dialog)
    assertFalse(ui.busy)
  }

  @Test
  fun `a merge needs two sources before it offers a folder to keep`() = runTest {
    val other = ShelfCollection("other", "Science")
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder, other)))
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startMerge()
    ui.pickFolder(folder.id)
    ui.openMergeTargets()

    assertEquals(FolderPickPurpose.MergeSources, assertIs<FolderDialog.PickFolders>(ui.dialog).purpose)
    coVerify(exactly = 0) { store.merge(any(), any()) }
  }

  @Test
  fun `reordering writes the new order and reports a save`() = runTest {
    val other = ShelfCollection("other", "Science")
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder, other)))
      coEvery { reorder(any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.openReorder()
    assertEquals(FolderDialog.Reorder, ui.dialog)
    ui.reorder(listOf(other.id, folder.id))
    runCurrent()

    coVerify(exactly = 1) { store.reorder(listOf(other.id, folder.id)) }
    assertEquals(ShelfCollectionMessage.Saved, ui.message)
    assertNull(ui.dialog)
  }

  @Test
  fun `a cloud directory joins the row and the saved order covers both kinds`() = runTest {
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope, cloudState = mutableStateOf(listOf(cloud)))
    runCurrent()

    assertEquals(listOf(ShelfTile.Folder(folder), ShelfTile.Cloud(cloud)), ui.tiles)

    ui.openReorder()
    assertEquals(FolderDialog.Reorder, ui.dialog)
    ui.reorderTiles(listOf(cloud.tileKey, folder.id))
    runCurrent()

    coVerify(exactly = 1) { store.reorderTiles(listOf(cloud.tileKey, folder.id), setOf(folder.id, cloud.tileKey)) }
    assertEquals(ShelfCollectionMessage.Saved, ui.message)
  }

  @Test
  fun `batch removal takes folders and cloud shortcuts out of the row in one go`() = runTest {
    val removed = mutableListOf<CloudDriveMapping>()
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    }
    val ui = ShelfCollectionsUi(
      store,
      mutableStateOf(null),
      backgroundScope,
      cloudState = mutableStateOf(listOf(cloud)),
      onRemoveCloud = { removed += it },
    )
    runCurrent()

    ui.manageFolders()
    ui.selectAllFoldersForDeletion()
    ui.confirmSelectedFolderDeletion()
    ui.deleteSelectedFolders()
    runCurrent()

    coVerify(exactly = 1) { store.deleteAll(setOf(folder.id)) }
    coVerify(exactly = 1) { store.forgetCloudCovers(listOf(cloud.tileKey)) }
    assertEquals(listOf(cloud), removed)
    assertEquals(ShelfCollectionMessage.Removed(folders = 1, clouds = 1), ui.message)
  }

  @Test
  fun `failed shortcut leaves its cover intact and later removals still run`() = runTest {
    val failed = cloud.copy(entry = cloud.entry.copy(id = "two"))
    val last = cloud.copy(entry = cloud.entry.copy(id = "three"))
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    }
    val ui = ShelfCollectionsUi(
      store,
      mutableStateOf(null),
      backgroundScope,
      cloudState = mutableStateOf(listOf(cloud, failed, last)),
      onRemoveCloud = { if (it == failed) throw IOException() },
    )
    runCurrent()
    ui.manageFolders()
    ui.selectAllFoldersForDeletion()
    ui.confirmSelectedFolderDeletion()
    ui.deleteSelectedFolders()
    runCurrent()

    coVerify(exactly = 1) { store.forgetCloudCovers(listOf(cloud.tileKey, last.tileKey)) }
    assertEquals(ShelfCollectionMessage.Removed(folders = 1, clouds = 2, failed = 1), ui.message)
    assertNull(ui.dialog)
    assertFalse(ui.busy)
  }

  @Test
  fun `cancelled removal stops the batch and only clears completed covers`() = runTest {
    val cancelled = cloud.copy(entry = cloud.entry.copy(id = "two"))
    val last = cloud.copy(entry = cloud.entry.copy(id = "three"))
    val attempts = mutableListOf<CloudDriveMapping>()
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState())
    }
    val ui = ShelfCollectionsUi(
      store,
      mutableStateOf(null),
      backgroundScope,
      cloudState = mutableStateOf(listOf(cloud, cancelled, last)),
      onRemoveCloud = {
        attempts += it
        if (it == cancelled) throw CancellationException()
      },
    )
    runCurrent()
    ui.manageFolders()
    ui.selectAllFoldersForDeletion()
    ui.confirmSelectedFolderDeletion()
    ui.deleteSelectedFolders()
    runCurrent()

    assertEquals(listOf(cloud, cancelled), attempts)
    coVerify(exactly = 1) { store.forgetCloudCovers(listOf(cloud.tileKey)) }
    assertNull(ui.message)
    assertFalse(ui.busy)
  }

  @Test
  fun `folder and cover failures do not hide a successful shortcut removal`() = runTest {
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
      coEvery { deleteAll(any()) } throws IOException()
      coEvery { forgetCloudCovers(any()) } throws IOException()
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(folder.id), backgroundScope, cloudState = mutableStateOf(listOf(cloud)))
    runCurrent()
    ui.manageFolders()
    ui.selectAllFoldersForDeletion()
    ui.confirmSelectedFolderDeletion()
    ui.deleteSelectedFolders()
    runCurrent()

    assertEquals(folder, ui.activeFolder)
    assertEquals(ShelfCollectionMessage.Removed(folders = 0, clouds = 1, failed = 1, coversCleared = false), ui.message)
  }

  @Test
  fun `a drop on a cloud directory is refused with a message instead of moving the book`() = runTest {
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope, cloudState = mutableStateOf(listOf(cloud)))
    runCurrent()

    val target = ShelfFolderDragState.Target(cloud.tileKey, acceptsBooks = false)
    ui.drag.updateBounds(target, Rect(0f, 0f, 100f, 100f))
    ui.drag.start(first, Offset(50f, 50f))
    val dropped = ui.drag.drop()

    assertTrue(dropped)
    assertEquals(ShelfCollectionMessage.CloudUnsupported, ui.message)
    coVerify(exactly = 0) { store.moveAll(any(), any()) }
  }

  @Test
  fun `a cloud directory can only change its cover`() = runTest {
    val store = mockk<ShelfCollectionsStore>(relaxed = true) {
      every { state } returns MutableStateFlow(ShelfCollectionsState(listOf(folder)))
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope, cloudState = mutableStateOf(listOf(cloud)))
    runCurrent()

    ui.editCloudCover(cloud)
    assertEquals(FolderDialog.CloudCover(cloud.tileKey), ui.dialog)
    ui.saveCloudCover(cloud.tileKey, null, true)
    runCurrent()

    coVerify(exactly = 1) { store.saveCloudCover(cloud.tileKey, null, true) }
    assertEquals(ShelfCollectionMessage.Saved, ui.message)
  }

  @Test
  fun `moving a folder sends every book of it to the picked destination`() = runTest {
    val other = ShelfCollection("other", "Science")
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(listOf(folder, other), mapOf(first.value to folder.id, second.value to folder.id)),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
      coEvery { moveAll(any(), any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchMove()
    ui.pickFolder(folder.id)
    assertEquals(FolderPickPurpose.MoveTarget, assertIs<FolderDialog.PickFolders>(ui.dialog).purpose)
    ui.pickFolder(other.id)
    runCurrent()

    coVerify(exactly = 1) { store.moveAll(setOf(first, second), other.id) }
    assertEquals(ShelfCollectionMessage.Moved(2, other.name), ui.message)
    assertNull(ui.dialog)
  }

  @Test
  fun `moving a folder to the main shelf files its books there`() = runTest {
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(listOf(folder), mapOf(first.value to folder.id)),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
      coEvery { moveAll(any(), any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchMove()
    ui.pickFolder(folder.id)
    ui.pickFolder(null)
    runCurrent()

    coVerify(exactly = 1) { store.moveAll(setOf(first), null) }
    assertEquals(ShelfCollectionMessage.Moved(1, null), ui.message)
  }

  @Test
  fun `exporting sends the picked books of the folder back to the main shelf`() = runTest {
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(listOf(folder), mapOf(first.value to folder.id, second.value to folder.id)),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
      coEvery { moveAll(any(), any()) } returns Unit
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchExport()
    ui.pickFolder(folder.id)
    assertEquals(folder, assertIs<FolderDialog.ExportBooks>(ui.dialog).folder)
    ui.exportBooks(setOf(first))
    runCurrent()

    coVerify(exactly = 1) { store.moveAll(setOf(first), null) }
    assertEquals(ShelfCollectionMessage.Moved(1, null), ui.message)
    assertNull(ui.dialog)
  }

  @Test
  fun `organizing steps close when the folders they work on disappear`() = runTest {
    val other = ShelfCollection("other", "Science")
    val snapshot = MutableStateFlow(
      ShelfCollectionsState(
        listOf(folder, other),
        bookFolders = mapOf(first.value to folder.id),
      ),
    )
    val store = mockk<ShelfCollectionsStore> {
      every { state } returns snapshot
    }
    val ui = ShelfCollectionsUi(store, mutableStateOf(null), backgroundScope)
    runCurrent()

    ui.startBatchMove()
    ui.pickFolder(folder.id)
    assertIs<FolderDialog.PickFolders>(ui.dialog)
    snapshot.value = ShelfCollectionsState(listOf(other))
    runCurrent()
    assertNull(ui.dialog)

    snapshot.value = ShelfCollectionsState(listOf(folder, other))
    runCurrent()
    ui.startMerge()
    ui.pickFolder(folder.id)
    ui.pickFolder(other.id)
    ui.openMergeTargets()
    ui.pickFolder(other.id)
    assertIs<FolderDialog.ConfirmMerge>(ui.dialog)
    snapshot.value = ShelfCollectionsState(listOf(other))
    runCurrent()
    assertNull(ui.dialog)

    snapshot.value = ShelfCollectionsState(
      listOf(folder),
      bookFolders = mapOf(first.value to folder.id),
    )
    runCurrent()
    ui.startBatchExport()
    ui.pickFolder(folder.id)
    assertIs<FolderDialog.ExportBooks>(ui.dialog)
    snapshot.value = ShelfCollectionsState()
    runCurrent()
    assertNull(ui.dialog)
  }
}
