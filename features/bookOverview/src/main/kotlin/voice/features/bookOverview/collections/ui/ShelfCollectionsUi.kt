package voice.features.bookOverview.collections.ui

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import voice.core.cloudDrive.CloudDriveMapping
import voice.core.data.BookId
import voice.core.logging.api.Logger
import voice.features.bookOverview.collections.model.AlreadyRegisteredException
import voice.features.bookOverview.collections.model.EmptyLocalFolderException
import voice.features.bookOverview.collections.model.ShelfCollection
import voice.features.bookOverview.collections.model.ShelfCollectionsState
import voice.features.bookOverview.collections.model.ShelfCollectionsStore
import voice.features.bookOverview.collections.model.ShelfLocalFolderImporter
import voice.features.bookOverview.collections.model.ShelfTile
import voice.features.bookOverview.collections.model.bookIdsIn
import voice.features.bookOverview.collections.model.shelfTiles
import voice.features.bookOverview.collections.model.tileKey

@Composable
internal fun rememberShelfCollectionsUi(
  store: ShelfCollectionsStore,
  cloudMappings: List<CloudDriveMapping> = emptyList(),
  localFolderImporter: ShelfLocalFolderImporter? = null,
  onOpenCloud: (CloudDriveMapping) -> Unit = {},
  onRemoveCloud: suspend (CloudDriveMapping) -> Unit = {},
): ShelfCollectionsUi {
  val activeId = rememberSaveable { mutableStateOf<String?>(null) }
  val dialog = rememberSaveable(stateSaver = FolderDialogSaver) { mutableStateOf<FolderDialog?>(null) }
  val scope = rememberCoroutineScope()
  // The drive reports its directories on its own schedule: the holder keeps the
  // row in step with them without rebuilding the whole folder state holder.
  val clouds = remember { mutableStateOf(emptyList<CloudDriveMapping>()) }
  val open by rememberUpdatedState(onOpenCloud)
  val remove by rememberUpdatedState(onRemoveCloud)
  val ui = remember(store, activeId, scope, dialog, localFolderImporter) {
    ShelfCollectionsUi(
      store = store,
      activeId = activeId,
      scope = scope,
      dialogState = dialog,
      cloudState = clouds,
      localFolderImporter = localFolderImporter,
      onOpenCloud = { open(it) },
      onRemoveCloud = { remove(it) },
    )
  }
  SideEffect { clouds.value = cloudMappings }
  return ui
}

@Stable
internal class ShelfCollectionsUi(
  private val store: ShelfCollectionsStore,
  private val activeId: androidx.compose.runtime.MutableState<String?>,
  private val scope: CoroutineScope,
  private val dialogState: androidx.compose.runtime.MutableState<FolderDialog?> = mutableStateOf(null),
  private val cloudState: androidx.compose.runtime.MutableState<List<CloudDriveMapping>> = mutableStateOf(emptyList()),
  private val localFolderImporter: ShelfLocalFolderImporter? = null,
  private val onOpenCloud: (CloudDriveMapping) -> Unit = {},
  private val onRemoveCloud: suspend (CloudDriveMapping) -> Unit = {},
) {
  private val cloudMappings: List<CloudDriveMapping> get() = cloudState.value
  var state by mutableStateOf(ShelfCollectionsState())
    private set
  var loading by mutableStateOf(true)
    private set
  var loadFailed by mutableStateOf(false)
    private set
  val activeFolder: ShelfCollection? get() = state.collections.firstOrNull { it.id == activeId.value }
  val canMutate: Boolean get() = !busy && !loading && !loadFailed
  var showCreateFolderHint by mutableStateOf(false)
    private set
  val drag = ShelfFolderDragState(onMove = ::move, onUnsupportedDrop = ::announceUnsupportedDrop)

  /**
   * The whole shelf row: shelf folders and mapped cloud directories in the one
   * order they are shown and reordered in.
   */
  val tiles: List<ShelfTile> get() = shelfTiles(state.collections, cloudMappings, state.tileOrder)

  internal val cloudTiles: List<ShelfTile.Cloud> get() = tiles.filterIsInstance<ShelfTile.Cloud>()

  internal var dialog: FolderDialog? by dialogState
    private set
  internal var busy by mutableStateOf(false)
    private set

  /** True while a picked device folder is being registered and scanned. */
  internal var importing by mutableStateOf(false)
    private set
  internal var failure: ShelfCollectionFailure? by mutableStateOf(null)
    private set
  internal val failed: Boolean get() = failure != null
  internal var message: ShelfCollectionMessage? by mutableStateOf(null)
    private set
  internal var messageVersion by mutableLongStateOf(0L)
    private set
  private var hintAcknowledgementStarted = false
  private var loadJob: Job? = null

  init {
    reload()
  }

  fun reload() {
    loadJob?.cancel()
    loading = true
    loadFailed = false
    loadJob = scope.launch {
      try {
        store.state.collect {
          state = it
          loading = false
          // A folder may disappear outside this screen (backup restore, sync).
          // Keep both the active location and any saved dialog aimed at live ids.
          if (activeId.value != null && it.collections.none { folder -> folder.id == activeId.value }) {
            activeId.value = null
          }
          reconcileDialog(it.collections)
          if (!it.createFolderHintShown && !hintAcknowledgementStarted) {
            showCreateFolderHint = true
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not load shelf folders")
        loading = false
        loadFailed = true
      }
    }
  }

  private fun reconcileDialog(collections: List<ShelfCollection>) {
    val validIds = collections.mapTo(mutableSetOf()) { it.id }
    val validKeys = tiles.mapTo(mutableSetOf()) { it.key }
    dialog = when (val current = dialog) {
      is FolderDialog.Editor -> current.takeIf { it.folder == null || it.folder.id in validIds }
      is FolderDialog.AddBooks -> current.takeIf { it.folder.id in validIds }
      is FolderDialog.ExportBooks -> current.takeIf { it.folder.id in validIds }
      is FolderDialog.CloudCover -> current.takeIf { it.key in validKeys }
      is FolderDialog.DeleteMany -> {
        if (validKeys.isEmpty()) {
          null
        } else {
          val selectedIds = current.selectedIds.intersect(validKeys)
          current.copy(selectedIds = selectedIds, confirming = current.confirming && selectedIds.isNotEmpty())
        }
      }
      is FolderDialog.PickFolders -> {
        val sources = current.sources.intersect(validIds)
        when {
          current.purpose == FolderPickPurpose.MergeSources && validIds.size < 2 ->
            FolderDialog.EmptyAction(current.purpose, FolderActionEmpty.NeedTwoFolders)
          validIds.isEmpty() -> FolderDialog.EmptyAction(current.purpose, FolderActionEmpty.NoFolders)
          // a step that lost the folders it works on has nothing left to offer
          current.purpose == FolderPickPurpose.MoveTarget -> current.copy(sources = sources).takeIf { sources.isNotEmpty() }
          current.purpose == FolderPickPurpose.MergeTarget -> current.copy(sources = sources).takeIf { sources.size >= 2 }
          else -> current.copy(sources = sources)
        }
      }
      is FolderDialog.ConfirmMerge -> {
        val sources = current.sources.intersect(validIds)
        current.copy(sources = sources).takeIf { it.targetId in validIds && (sources - it.targetId).isNotEmpty() }
      }
      FolderDialog.Reorder -> current.takeIf { tiles.size > 1 }
      else -> current
    }
  }

  fun open(folder: ShelfCollection) {
    drag.clear()
    activeId.value = folder.id
  }

  fun close() {
    drag.clear()
    activeId.value = null
  }

  /** A cloud directory is browsed on the drive, it is never a shelf location. */
  fun openCloud(mapping: CloudDriveMapping) {
    drag.clear()
    onOpenCloud(mapping)
  }

  fun create() {
    dismissCreateFolderHint()
    show(FolderDialog.Editor(null))
  }

  suspend fun acknowledgeCreateFolderHint() {
    if (!showCreateFolderHint || hintAcknowledgementStarted) return
    hintAcknowledgementStarted = true
    try {
      store.markCreateFolderHintShown()
    } catch (e: CancellationException) {
      hintAcknowledgementStarted = false
      throw e
    } catch (e: Exception) {
      hintAcknowledgementStarted = false
      Logger.w(e, "Could not save shelf folder hint state")
    }
  }

  fun dismissCreateFolderHint() {
    showCreateFolderHint = false
  }

  fun edit(folder: ShelfCollection) = show(FolderDialog.Editor(folder))

  /** Long press on a cloud directory: only its cover can be changed. */
  fun editCloudCover(mapping: CloudDriveMapping) = show(FolderDialog.CloudCover(mapping.tileKey))

  fun manageFolders() {
    if (tiles.isNotEmpty()) {
      show(FolderDialog.DeleteMany())
    } else {
      show(FolderDialog.EmptyAction(null, FolderActionEmpty.NoFolders))
    }
  }

  fun selectFolderForDeletion(
    id: String,
    selected: Boolean,
  ) {
    if (busy) return
    val current = dialog as? FolderDialog.DeleteMany ?: return
    if (current.confirming || tiles.none { it.key == id }) return
    dialog = current.copy(selectedIds = if (selected) current.selectedIds + id else current.selectedIds - id)
  }

  fun selectAllFoldersForDeletion() {
    if (busy) return
    val current = dialog as? FolderDialog.DeleteMany ?: return
    if (current.confirming) return
    val keys = tiles.mapTo(linkedSetOf()) { it.key }
    dialog = current.copy(selectedIds = if (current.selectedIds.containsAll(keys)) emptySet() else keys)
  }

  fun confirmSelectedFolderDeletion() {
    if (busy || loading || loadFailed) return
    val current = dialog as? FolderDialog.DeleteMany ?: return
    val validIds = current.selectedIds.intersect(tiles.mapTo(mutableSetOf()) { it.key })
    if (validIds.isNotEmpty()) dialog = current.copy(selectedIds = validIds, confirming = true)
  }

  fun backToFolderSelection() {
    if (busy) return
    val current = dialog as? FolderDialog.DeleteMany ?: return
    dialog = current.copy(confirming = false)
  }

  fun deleteSelectedFolders() {
    val current = dialog as? FolderDialog.DeleteMany ?: return
    if (!current.confirming || current.selectedIds.isEmpty()) return
    val ids = current.selectedIds
    val selected = tiles.filter { it.key in ids }
    if (selected.isEmpty()) return
    val folderIds = selected.filterIsInstance<ShelfTile.Folder>().mapTo(linkedSetOf()) { it.folder.id }
    val clouds = selected.filterIsInstance<ShelfTile.Cloud>().map { it.mapping }
    mutateWithResult {
      // Local folders share one transaction. Each drive shortcut is independent.
      val foldersRemoved = folderIds.isNotEmpty() && tryRemoval { store.deleteAll(folderIds) }
      if (foldersRemoved && activeId.value in folderIds) close()
      val removedKeys = mutableListOf<String>()
      var coversCleared = true
      try {
        for (cloud in clouds) {
          if (tryRemoval { onRemoveCloud(cloud) }) removedKeys += cloud.tileKey
        }
      } finally {
        // Cancellation stops the batch, but already removed shortcuts still own covers.
        if (removedKeys.isNotEmpty()) {
          withContext(NonCancellable) {
            coversCleared = tryRemoval { store.forgetCloudCovers(removedKeys) }
          }
        }
      }
      currentCoroutineContext().ensureActive()
      val folders = if (foldersRemoved) folderIds.size else 0
      ShelfCollectionMessage.Removed(folders, removedKeys.size, selected.size - folders - removedKeys.size, coversCleared)
    }
  }

  private suspend fun tryRemoval(operation: suspend () -> Unit): Boolean {
    currentCoroutineContext().ensureActive()
    return try {
      operation()
      true
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w(e, "Could not remove a shelf item or its cover")
      false
    }
  }

  fun addBooks(folder: ShelfCollection) = show(FolderDialog.AddBooks(folder))

  fun openReorder() = show(FolderDialog.Reorder)

  /** Batch import: pick the destination folder, then file books into it. */
  fun startBatchImport() = startFolderAction(FolderPickPurpose.ImportTarget)

  /** Batch export: pick a folder, then send its books back to the main shelf. */
  fun startBatchExport() = startFolderAction(FolderPickPurpose.ExportSource)

  /** Batch move: pick a folder, then the folder or main shelf it moves into. */
  fun startBatchMove() = startFolderAction(FolderPickPurpose.MoveSource)

  fun startMerge() = startFolderAction(FolderPickPurpose.MergeSources)

  private fun startFolderAction(purpose: FolderPickPurpose) {
    if (state.collections.isEmpty()) {
      show(FolderDialog.EmptyAction(purpose, FolderActionEmpty.NoFolders))
      return
    }
    if (purpose == FolderPickPurpose.MergeSources && state.collections.size < 2) {
      show(FolderDialog.EmptyAction(purpose, FolderActionEmpty.NeedTwoFolders))
      return
    }
    show(FolderDialog.PickFolders(purpose))
  }

  /**
   * One folder pick of the running step. A null id is the main shelf, which is
   * only a valid destination for a move.
   */
  fun pickFolder(
    folderId: String?,
    knownBooks: Set<BookId> = emptySet(),
  ) {
    val current = dialog as? FolderDialog.PickFolders ?: return
    val folder = folderId?.let { id -> state.collections.firstOrNull { it.id == id } }
    if (folderId != null && folder == null) return
    when (current.purpose) {
      FolderPickPurpose.ImportTarget -> folder?.let(::addBooks)
      FolderPickPurpose.ExportSource -> folder?.let {
        if ((state.bookIdsIn(it.id)).isEmpty()) {
          show(FolderDialog.EmptyAction(current.purpose, FolderActionEmpty.EmptyFolder))
        } else {
          show(FolderDialog.ExportBooks(it))
        }
      }
      FolderPickPurpose.MoveSource -> folder?.let {
        val filed = state.bookIdsIn(it.id)
        val books = if (knownBooks.isEmpty()) filed else filed.filterTo(linkedSetOf()) { id -> id in knownBooks }
        if (books.isEmpty()) {
          show(FolderDialog.EmptyAction(current.purpose, FolderActionEmpty.EmptyFolder))
        } else {
          show(FolderDialog.PickFolders(FolderPickPurpose.MoveTarget, setOf(it.id)))
        }
      }
      FolderPickPurpose.MoveTarget -> moveFolder(current.sources.firstOrNull(), folderId, knownBooks)
      FolderPickPurpose.MergeSources -> selectMergeSource(folderId)
      FolderPickPurpose.MergeTarget -> folder?.let { show(FolderDialog.ConfirmMerge(current.sources, it.id)) }
    }
  }

  private fun selectMergeSource(folderId: String?) {
    if (folderId == null) return
    val current = dialog as? FolderDialog.PickFolders ?: return
    dialog = current.copy(
      sources = if (folderId in current.sources) current.sources - folderId else current.sources + folderId,
    )
  }

  fun openMergeTargets() {
    val current = dialog as? FolderDialog.PickFolders ?: return
    if (current.sources.size < 2) return
    show(FolderDialog.PickFolders(FolderPickPurpose.MergeTarget, current.sources))
  }

  fun reorder(order: List<String>) {
    if (order.isEmpty()) return
    mutate(ShelfCollectionMessage.Saved) { store.reorder(order) }
  }

  /** Saves the order of the whole row, cloud directories included. */
  fun reorderTiles(order: List<String>) {
    if (order.isEmpty()) return
    val knownKeys = tiles.mapTo(mutableSetOf()) { it.key }
    mutate(ShelfCollectionMessage.Saved) { store.reorderTiles(order, knownKeys) }
  }

  fun exportBooks(bookIds: Set<BookId>) {
    if (bookIds.isEmpty()) return
    mutate(ShelfCollectionMessage.Moved(bookIds.size, null)) { store.moveAll(bookIds, null) }
  }

  fun moveFolder(
    folderId: String?,
    targetId: String?,
    knownBooks: Set<BookId> = emptySet(),
  ) {
    if (folderId == null || folderId == targetId) {
      dismiss()
      return
    }
    // A membership can outlive its book (a failed cleanup, an old file). Moving
    // it would carry the stale id into another folder and count a book that is
    // not there, so only books that are still on the shelf are moved.
    val filed = state.bookIdsIn(folderId)
    val books = if (knownBooks.isEmpty()) filed else filed.filterTo(linkedSetOf()) { it in knownBooks }
    if (books.isEmpty()) {
      dismiss()
      return
    }
    val destination = state.collections.firstOrNull { it.id == targetId }?.name
    mutate(ShelfCollectionMessage.Moved(books.size, destination)) { store.moveAll(books, targetId) }
  }

  fun merge(
    sources: Set<String>,
    targetId: String?,
  ) {
    val dissolving = sources - setOfNotNull(targetId)
    if (targetId == null || dissolving.isEmpty()) return
    mutate(ShelfCollectionMessage.Merged(dissolving.size)) { store.merge(dissolving, targetId) }
  }

  fun confirmMerge() {
    val current = dialog as? FolderDialog.ConfirmMerge ?: return
    merge(current.sources, current.targetId)
  }

  fun moveBooks(
    bookIds: Set<BookId>,
    id: String?,
  ) {
    if (bookIds.isEmpty()) return
    val validFolders = state.collections.mapTo(mutableSetOf()) { it.id }
    val changed = bookIds.filterTo(mutableSetOf()) { book ->
      state.bookFolders[book.value]?.takeIf { it in validFolders } != id
    }
    if (changed.isEmpty()) {
      dismiss()
      return
    }
    val destination = state.collections.firstOrNull { it.id == id }?.name
    mutate(ShelfCollectionMessage.Moved(changed.size, destination)) { store.moveAll(changed, id) }
  }

  fun move(
    bookId: BookId,
    id: String?,
  ) = moveBooks(setOf(bookId), id)

  internal fun coverFile(folder: ShelfCollection) = store.coverFile(folder)

  internal fun cloudCoverFile(key: String) = store.cloudCoverFile(state.cloudCovers[key])

  internal fun save(
    id: String?,
    name: String,
    newCover: Uri?,
    resetCover: Boolean,
  ) {
    if (name.isBlank()) return
    mutate(ShelfCollectionMessage.Saved) { store.save(id, name, newCover, resetCover) }
  }

  /** Whether the create dialog can offer importing a folder of the device. */
  internal val canImportLocalFolder: Boolean get() = localFolderImporter != null

  /**
   * Imports the picked folder: a folder of several books becomes a bookshelf
   * folder holding each of them, a single book joins the main shelf.
   */
  internal fun importLocalFolder(
    treeUri: Uri,
    name: String,
  ) {
    val importer = localFolderImporter ?: return
    if (busy || loading || loadFailed) return
    busy = true
    importing = true
    failure = null
    scope.launch {
      try {
        val imported = importer.import(treeUri, name.trim())
        dialog = null
        announce(ShelfCollectionMessage.Imported(imported.folderName, imported.bookCount))
      } catch (e: CancellationException) {
        throw e
      } catch (e: EmptyLocalFolderException) {
        failure = ShelfCollectionFailure.Empty
        if (dialog == null) dialog = FolderDialog.Error
      } catch (e: AlreadyRegisteredException) {
        failure = ShelfCollectionFailure.AlreadyRegistered
        if (dialog == null) dialog = FolderDialog.Error
      } catch (e: Exception) {
        Logger.w(e, "Could not import a local folder")
        failure = if (e is IllegalArgumentException) {
          ShelfCollectionFailure.Invalid
        } else {
          ShelfCollectionFailure.Storage
        }
        if (dialog == null) dialog = FolderDialog.Error
      } finally {
        busy = false
        importing = false
      }
    }
  }

  internal fun saveCloudCover(
    key: String,
    newCover: Uri?,
    resetCover: Boolean,
  ) {
    if (key.isBlank()) return
    // A directory that left the row while its cover was being edited must not
    // leave a cover behind for a tile nobody can open.
    if (tiles.none { it.key == key }) {
      dismiss()
      return
    }
    mutate(ShelfCollectionMessage.Saved) { store.saveCloudCover(key, newCover, resetCover) }
  }

  internal fun consumeMessage(version: Long = messageVersion) {
    if (version == messageVersion) message = null
  }

  internal fun dismiss() {
    if (busy) return
    dialog = null
    failure = null
  }

  private fun show(value: FolderDialog) {
    if (busy) return
    if (loading || loadFailed) {
      // The folders are not ready yet. Answering keeps the tap from looking
      // ignored instead of dropping it silently.
      announce(ShelfCollectionMessage.NotReady)
      return
    }
    failure = null
    dialog = value
  }

  private fun announce(value: ShelfCollectionMessage) {
    messageVersion++
    message = value
  }

  /** A drop that cannot work is answered, never swallowed. */
  private fun announceUnsupportedDrop(bookId: BookId) {
    announce(ShelfCollectionMessage.CloudUnsupported)
  }

  private fun mutate(
    success: ShelfCollectionMessage,
    operation: suspend () -> Unit,
  ) = mutateWithResult {
    operation()
    success
  }

  private fun mutateWithResult(operation: suspend () -> ShelfCollectionMessage) {
    if (busy || loading || loadFailed) return
    busy = true
    failure = null
    scope.launch {
      try {
        val success = operation()
        drag.clear()
        dialog = null
        announce(success)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not update shelf folders")
        // the two failures a user can act on are told apart: a duplicate name or
        // a folder that is gone reads differently from a write that failed
        failure = if (e is IllegalArgumentException) {
          ShelfCollectionFailure.Invalid
        } else {
          ShelfCollectionFailure.Storage
        }
        if (dialog == null) dialog = FolderDialog.Error
      } finally {
        busy = false
      }
    }
  }
}

internal sealed interface FolderDialog {
  data class Editor(val folder: ShelfCollection?) : FolderDialog

  /** Cover of a cloud directory tile: its name belongs to the drive. */
  data class CloudCover(val key: String) : FolderDialog
  data class DeleteMany(
    val selectedIds: Set<String> = emptySet(),
    val confirming: Boolean = false,
  ) : FolderDialog
  data class AddBooks(val folder: ShelfCollection) : FolderDialog
  data object Reorder : FolderDialog
  data class ExportBooks(val folder: ShelfCollection) : FolderDialog
  data class EmptyAction(
    val purpose: FolderPickPurpose?,
    val reason: FolderActionEmpty,
  ) : FolderDialog
  data class PickFolders(
    val purpose: FolderPickPurpose,
    val sources: Set<String> = emptySet(),
  ) : FolderDialog

  data class ConfirmMerge(
    val sources: Set<String>,
    val targetId: String,
  ) : FolderDialog

  data object Error : FolderDialog
}

internal enum class FolderActionEmpty {
  NoFolders,
  NeedTwoFolders,
  EmptyFolder,
}

/** The organizing step a folder list is being shown for. */
internal enum class FolderPickPurpose {
  ImportTarget,
  ExportSource,
  MoveSource,
  MoveTarget,
  MergeSources,
  MergeTarget,
}

internal sealed interface ShelfCollectionMessage {
  data object Saved : ShelfCollectionMessage

  /**
   * A folder of the device was imported. [folderName] is null when the single
   * book it held went straight to the main shelf.
   */
  data class Imported(
    val folderName: String?,
    val bookCount: Int,
  ) : ShelfCollectionMessage

  /** [folders] shelf folders and [clouds] cloud directory shortcuts left the row. */
  data class Removed(
    val folders: Int,
    val clouds: Int,
    val failed: Int = 0,
    val coversCleared: Boolean = true,
  ) : ShelfCollectionMessage
  data class Moved(
    val count: Int,
    val destination: String?,
  ) : ShelfCollectionMessage
  data object NotReady : ShelfCollectionMessage
  data class Merged(val count: Int) : ShelfCollectionMessage

  /** A cloud directory cannot take shelf books: the drop is refused, not ignored. */
  data object CloudUnsupported : ShelfCollectionMessage
}

/** Why a folder operation failed, in terms the user can act on. */
internal enum class ShelfCollectionFailure {
  /** Duplicate name, or the target folder was removed. */
  Invalid,

  /** The picked folder holds no audio, so there is nothing to import. */
  Empty,

  /** Every book of the picked folder is already registered. */
  AlreadyRegistered,

  /** The folder data could not be read or written. */
  Storage,
}
