package voice.features.podcast

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.podcast.PodcastEpisode
import voice.core.podcast.PodcastFeed
import voice.core.podcast.PodcastFolder
import voice.core.podcast.PodcastFoldersState
import voice.core.podcast.PodcastIds
import voice.core.podcast.PodcastRepository
import voice.core.podcast.inPodcastFolder
import voice.core.podcast.isValidPodcastFolderName
import voice.core.podcast.uncategorised
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.core.strings.R as StringsR

@Inject
class PodcastSourcesViewModel(
  private val application: Application,
  private val gateway: PodcastGateway,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
) {

  private val scope = MainScope(dispatcherProvider)
  private val uiState = MutableStateFlow(SourcesUiState())

  @Composable
  fun viewState(): PodcastSourcesViewState {
    val feeds by remember { gateway.feedsFlow }.collectAsState(initial = emptyList())
    val folders by remember { gateway.foldersFlow }.collectAsState(initial = PodcastFoldersState())
    val episodesMap by remember { gateway.episodesMapFlow }.collectAsState()
    val shelfFeedIds by remember { gateway.shelfFeedIdsFlow }.collectAsState(initial = emptySet())
    val ui by uiState.collectAsState()

    return PodcastSourcesViewState(

      feeds = feeds,
      folders = folders,
      selectedFolderId = ui.selectedFolderId,
      folderEditor = ui.folderEditor,
      folderPicker = ui.folderPicker,
      selectionMode = ui.selectionMode,
      selectedFeedIds = ui.selectedFeedIds,
      pendingBatchUnsubscribeCount = ui.pendingBatchUnsubscribeCount,
      unsubscribingSelected = ui.unsubscribingSelected,
      shelfFeedIds = shelfFeedIds,
      importUrlDialogOpen = ui.importUrlDialogOpen,
      importUrlInput = ui.importUrlInput,
      importingUrl = ui.importingUrl,
      importUrlError = ui.importUrlError,
      importFolderId = ui.importFolderId,
      importFolderSheetOpen = ui.importFolderSheetOpen,
      importingFile = ui.importingFile,
      refreshingFeedIds = ui.refreshingFeedIds,
      pendingUnsubscribeFeed = ui.pendingUnsubscribeFeed,
      pendingDeleteFolder = ui.pendingDeleteFolder,
      snackbarMessage = ui.snackbarMessage,
    )
  }

  fun back() {
    navigator.goBack()
  }

  fun openImportUrlDialog() {
    uiState.update {
      it.copy(
        importUrlError = null,
        importUrlDialogOpen = true,
        importFolderSheetOpen = false,
      )
    }
  }

  fun dismissImportUrlDialog() {
    uiState.update { state ->
      if (state.importingUrl) {
        state
      } else {
        state.copy(
          importUrlDialogOpen = false,
          importFolderSheetOpen = false,
          importUrlError = null,
        )
      }
    }
  }

  fun onImportUrlInputChange(value: String) {
    uiState.update {
      it.copy(
        importUrlInput = value,
        importUrlError = null,
      )
    }
  }

  fun confirmImportUrl() {
    val snapshot = uiState.value
    val url = snapshot.importUrlInput.trim()
    if (url.isEmpty() || snapshot.importingUrl) return
    uiState.update {
      it.copy(
        importingUrl = true,
        importUrlError = null,
      )
    }
    scope.launch {
      try {
        val message = when (val result = gateway.importFromUrl(url, addToShelf = false, folderId = snapshot.importFolderId)) {
          is PodcastRepository.ImportFromFileResult.SingleFeed ->
            "${application.getString(StringsR.string.podcast_subscribed_badge)}: ${result.parsed.feed.title}"
          is PodcastRepository.ImportFromFileResult.Opml ->
            application.getString(
              StringsR.string.podcast_opml_import_summary,
              result.summary.imported,
              result.summary.skipped,
              result.summary.failed,
            )
        }
        uiState.update {
          it.copy(
            importUrlDialogOpen = false,
            importFolderSheetOpen = false,
            importUrlInput = "",
            snackbarMessage = message,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update {
          it.copy(importUrlError = e.message ?: application.getString(StringsR.string.cloud_drive_error))
        }
      } finally {
        uiState.update { it.copy(importingUrl = false) }
      }
    }
  }

  fun importFromUri(uri: Uri) {
    if (uiState.value.importingFile) return
    val targetFolderId = uiState.value.importFolderId
    uiState.update { it.copy(importingFile = true) }
    scope.launch {
      try {
        val msg = when (val result = gateway.importFromUri(uri, addToShelf = false, folderId = targetFolderId)) {
          is PodcastRepository.ImportFromFileResult.SingleFeed -> {
            "${application.getString(StringsR.string.podcast_subscribed_badge)}: ${result.parsed.feed.title}"
          }
          is PodcastRepository.ImportFromFileResult.Opml -> {
            val summary = result.summary
            application.getString(
              StringsR.string.podcast_opml_import_summary,
              summary.imported,
              summary.skipped,
              summary.failed,
            )
          }
        }
        uiState.update { it.copy(snackbarMessage = msg) }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update {
          it.copy(snackbarMessage = e.message ?: application.getString(StringsR.string.cloud_drive_error))
        }
      } finally {
        uiState.update { it.copy(importingFile = false) }
      }
    }
  }

  fun refreshFeed(feedId: String) {
    if (feedId in uiState.value.refreshingFeedIds) return
    uiState.update { it.copy(refreshingFeedIds = it.refreshingFeedIds + feedId) }
    scope.launch {
      try {
        val before = gateway.feed(feedId)?.episodeCount ?: 0
        val refreshed = gateway.refreshFeed(feedId)
        val added = (refreshed.episodes.size - before).coerceAtLeast(0)
        uiState.update {
          it.copy(
            snackbarMessage = if (added > 0) {
              application.getString(StringsR.string.podcast_refresh_success_new, added, refreshed.feed.title)
            } else {
              application.getString(StringsR.string.podcast_refresh_success_latest, refreshed.feed.title)
            },
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update {
          it.copy(snackbarMessage = e.message ?: application.getString(StringsR.string.cloud_drive_error))
        }
      } finally {
        uiState.update { it.copy(refreshingFeedIds = it.refreshingFeedIds - feedId) }
      }
    }
  }

  fun toggleFeedEnabled(
    feedId: String,
    enabled: Boolean,
  ) {
    scope.launch {
      gateway.setFeedEnabled(feedId, enabled)
    }
  }

  fun requestUnsubscribe(feed: PodcastFeed) {
    uiState.update { it.copy(pendingUnsubscribeFeed = feed) }
  }

  fun dismissUnsubscribe() {
    uiState.update { it.copy(pendingUnsubscribeFeed = null) }
  }

  fun confirmUnsubscribe() {
    val target = uiState.value.pendingUnsubscribeFeed ?: return
    uiState.update { state ->
      state.copy(pendingUnsubscribeFeed = null)
    }
    scope.launch {
      gateway.unsubscribe(target.feedId, removeFromShelf = true)
    }
  }

  fun consumeSnackbar() {
    uiState.update { it.copy(snackbarMessage = null) }
  }

  // ---- folders -----------------------------------------------------------

  fun selectFolder(folderId: String?) {
    uiState.update { it.copy(selectedFolderId = folderId) }
  }

  fun openFolderEditor(folder: PodcastFolder?) {
    uiState.update {
      it.copy(
        folderEditor = PodcastFolderEditorState(
          folderId = folder?.id,
          name = folder?.name.orEmpty(),
        ),
      )
    }
  }

  fun dismissFolderEditor() {
    uiState.update { it.copy(folderEditor = null) }
  }

  fun onFolderNameChange(value: String) {
    uiState.update { state ->
      val editor = state.folderEditor ?: return@update state
      state.copy(folderEditor = editor.copy(name = value, error = null))
    }
  }

  fun confirmFolderEditor() {
    val editor = uiState.value.folderEditor ?: return
    if (editor.saving) return
    val name = editor.name.trim()
    if (!isValidPodcastFolderName(name)) {
      uiState.update {
        it.copy(
          folderEditor = editor.copy(error = application.getString(StringsR.string.podcast_folder_name_invalid)),
        )
      }
      return
    }
    uiState.update { it.copy(folderEditor = editor.copy(saving = true, error = null)) }
    scope.launch {
      try {
        if (editor.folderId == null) {
          val id = gateway.createFolder(name)
          uiState.update {
            it.copy(
              folderEditor = null,
              selectedFolderId = id,
              snackbarMessage = application.getString(StringsR.string.podcast_folder_created, name),
            )
          }
        } else {
          val renamed = gateway.renameFolder(editor.folderId, name)
          if (!renamed) {
            uiState.update {
              it.copy(
                folderEditor = editor.copy(
                  saving = false,
                  error = application.getString(StringsR.string.podcast_folder_name_taken),
                ),
              )
            }
          } else {
            uiState.update { it.copy(folderEditor = null) }
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update {
          it.copy(folderEditor = editor.copy(saving = false, error = e.message ?: application.getString(StringsR.string.cloud_drive_error)))
        }
      }
    }
  }

  /**
   * Deletes the folder the user is currently inside.
   *
   * Folders have no per-folder menu any more, so this is the only way to remove
   * one: its feeds stay subscribed and fall back to uncategorised.
   */
  fun requestDeleteActiveFolder(folderId: String) {
    scope.launch {
      val folder = gateway.foldersFlow.first().folders.firstOrNull { it.id == folderId } ?: return@launch
      uiState.update { it.copy(pendingDeleteFolder = folder) }
    }
  }

  fun dismissDeleteFolder() {
    uiState.update { it.copy(pendingDeleteFolder = null) }
  }

  fun confirmDeleteFolder() {
    val target = uiState.value.pendingDeleteFolder ?: return
    uiState.update {
      it.copy(
        pendingDeleteFolder = null,
        selectedFolderId = it.selectedFolderId?.takeUnless { id -> id == target.id },
      )
    }
    scope.launch {
      try {
        val _ = gateway.deleteFolders(listOf(target.id))
        uiState.update {
          it.copy(snackbarMessage = application.getString(StringsR.string.podcast_folder_deleted, target.name))
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update { it.copy(snackbarMessage = e.message ?: application.getString(StringsR.string.cloud_drive_error)) }
      }
    }
  }

  /** Opens the "move to folder" sheet for one feed. */

  // ---- batch selection ---------------------------------------------------

  fun toggleSelectionMode() {
    uiState.update { state ->
      if (state.selectionMode) {
        state.copy(selectionMode = false, selectedFeedIds = emptySet())
      } else {
        state.copy(selectionMode = true)
      }
    }
  }

  fun toggleFeedSelected(feedId: String) {
    uiState.update { state ->
      val next = if (feedId in state.selectedFeedIds) {
        state.selectedFeedIds - feedId
      } else {
        state.selectedFeedIds + feedId
      }
      state.copy(selectedFeedIds = next)
    }
  }

  /** Selects [visibleIds], or clears when they are all selected already. */
  fun selectAllVisibleFeeds(visibleIds: Collection<String>) {
    uiState.update { state ->
      val allSelected = visibleIds.isNotEmpty() && state.selectedFeedIds.containsAll(visibleIds)
      state.copy(selectedFeedIds = if (allSelected) emptySet() else visibleIds.toSet())
    }
  }

  /** Moves every selected feed into one folder, or out of all of them. */
  fun requestMoveSelected() {
    val selected = uiState.value.selectedFeedIds
    if (selected.isEmpty()) return
    uiState.update { it.copy(folderPicker = PodcastFolderPickerState(feedIds = selected.toList())) }
  }

  fun requestUnsubscribeSelected() {
    val selected = uiState.value.selectedFeedIds
    if (selected.isEmpty() || uiState.value.unsubscribingSelected) return
    uiState.update { it.copy(pendingBatchUnsubscribeCount = selected.size) }
  }

  fun dismissBatchUnsubscribe() {
    uiState.update { it.copy(pendingBatchUnsubscribeCount = null) }
  }

  fun confirmUnsubscribeSelected() {
    val selected = uiState.value.selectedFeedIds.toList()
    if (selected.isEmpty() || uiState.value.unsubscribingSelected) {
      uiState.update { it.copy(pendingBatchUnsubscribeCount = null) }
      return
    }
    uiState.update { it.copy(pendingBatchUnsubscribeCount = null, unsubscribingSelected = true) }
    scope.launch {
      var removed = 0
      var firstFailure: Exception? = null
      for (feedId in selected) {
        try {
          gateway.unsubscribe(feedId, removeFromShelf = true)
          removed++
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          if (firstFailure == null) firstFailure = e
        }
      }
      val failed = selected.size - removed
      uiState.update {
        val remaining = it.selectedFeedIds - selected.toSet()
        it.copy(
          selectedFeedIds = remaining,
          selectionMode = remaining.isNotEmpty(),
          unsubscribingSelected = false,
          snackbarMessage = when {
            failed == 0 -> application.getString(StringsR.string.podcast_batch_unsubscribed, removed)
            removed == 0 -> firstFailure?.message ?: application.getString(StringsR.string.cloud_drive_error)
            else -> application.getString(StringsR.string.podcast_batch_unsubscribe_partial, removed, failed)
          },
        )
      }
    }
  }

  fun dismissFolderPicker() {
    uiState.update { it.copy(folderPicker = null) }
  }

  fun confirmMoveFeed(folderId: String?) {
    val picker = uiState.value.folderPicker ?: return
    uiState.update { it.copy(folderPicker = null) }
    scope.launch {
      try {
        val _ = gateway.moveFeedsToFolder(picker.feedIds, folderId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        uiState.update { it.copy(snackbarMessage = e.message ?: application.getString(StringsR.string.cloud_drive_error)) }
      }
    }
  }

  fun openImportFolderSheet() {
    // The folder list replaces the form inside the same import sheet, so the
    // sheet stays composed and keeps its position instead of closing and
    // reopening on every pick.
    uiState.update { state ->
      if (!state.importUrlDialogOpen || state.importingUrl) {
        state
      } else {
        state.copy(importFolderSheetOpen = true)
      }
    }
  }

  fun dismissImportFolderSheet() {
    uiState.update { it.copy(importFolderSheetOpen = false) }
  }

  /** Picks the target folder from the list and returns to the import form. */
  fun pickImportFolder(folderId: String?) {
    uiState.update {
      it.copy(
        importFolderId = folderId,
        importFolderSheetOpen = false,
      )
    }
  }

  private data class SourcesUiState(
    val importUrlDialogOpen: Boolean = false,
    val importUrlInput: String = "",
    val importingUrl: Boolean = false,
    val importUrlError: String? = null,
    val importFolderId: String? = null,
    val importFolderSheetOpen: Boolean = false,
    val importingFile: Boolean = false,
    val refreshingFeedIds: Set<String> = emptySet(),
    val pendingUnsubscribeFeed: PodcastFeed? = null,
    val snackbarMessage: String? = null,
    val selectedFolderId: String? = null,
    val folderEditor: PodcastFolderEditorState? = null,
    val pendingDeleteFolder: PodcastFolder? = null,
    val folderPicker: PodcastFolderPickerState? = null,
    val selectionMode: Boolean = false,
    val selectedFeedIds: Set<String> = emptySet(),
    val pendingBatchUnsubscribeCount: Int? = null,
    val unsubscribingSelected: Boolean = false,
  )
}

/** The create/rename folder dialog. A null [folderId] means "create". */
data class PodcastFolderEditorState(
  val folderId: String? = null,
  val name: String = "",
  val saving: Boolean = false,
  val error: String? = null,
)

/** The "move to folder" sheet for the feeds in [feedIds]. */
data class PodcastFolderPickerState(val feedIds: List<String>)

data class PodcastSourcesViewState(
  val feeds: List<PodcastFeed>,
  val folders: PodcastFoldersState,
  val selectedFolderId: String?,
  val folderEditor: PodcastFolderEditorState?,
  val folderPicker: PodcastFolderPickerState?,
  val selectionMode: Boolean,
  val selectedFeedIds: Set<String>,
  val pendingBatchUnsubscribeCount: Int?,
  val unsubscribingSelected: Boolean,
  val shelfFeedIds: Set<String>,
  val importUrlDialogOpen: Boolean,
  val importUrlInput: String,
  val importingUrl: Boolean,
  val importUrlError: String?,
  val importFolderId: String?,
  val importFolderSheetOpen: Boolean,
  val importingFile: Boolean,
  val refreshingFeedIds: Set<String>,
  val pendingUnsubscribeFeed: PodcastFeed?,
  val pendingDeleteFolder: PodcastFolder?,
  val snackbarMessage: String?,
) {
  /** The folders the pickers can offer. */
  val folderOptions: List<PodcastFolder> get() = folders.folders

  /**
   * The tab that is really active. A selection pointing at a folder that no
   * longer exists (deleted on another screen, or by a restore) resolves to the
   * uncategorised tab: keeping it would show an empty list with no way back.
   */
  val activeFolderId: String?
    get() = selectedFolderId?.takeIf { id -> folders.folders.any { it.id == id } }

  /** Feeds of the current tab: the active folder, or the uncategorised ones. */
  val visibleFeeds: List<PodcastFeed>
    get() = activeFolderId?.let { feeds.inPodcastFolder(folders, it) } ?: feeds.uncategorised(folders)
}
