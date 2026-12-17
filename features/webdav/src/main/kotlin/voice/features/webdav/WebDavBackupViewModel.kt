package voice.features.webdav

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.BookId
import voice.core.data.backup.BackupBookOrigin
import voice.core.data.backup.BackupBookSelection
import voice.core.data.backup.ShelfBackupBook
import voice.core.data.backup.ShelfBackupFolderConflict
import voice.core.data.store.CurrentBookStore
import voice.core.playback.PlayerController
import voice.core.webdav.RestoredBook
import voice.core.webdav.SkippedBook
import voice.core.webdav.WebDavAutoBackupOutcome
import voice.core.webdav.WebDavAutoBackupRunner
import voice.core.webdav.WebDavAutoBackupSettings
import voice.core.webdav.WebDavAutoBackupState
import voice.core.webdav.WebDavBackup
import voice.core.webdav.WebDavBackupDeleteResult
import voice.core.webdav.WebDavBackupItem
import voice.core.webdav.WebDavBackupListResult
import voice.core.webdav.WebDavBackupLocation
import voice.core.webdav.WebDavBackupReadResult
import voice.core.webdav.WebDavBackupResult
import voice.core.webdav.WebDavBackupScope
import voice.core.webdav.WebDavBackupService
import voice.core.webdav.WebDavBackupSnapshot
import voice.core.webdav.WebDavBackupTargetStatus
import voice.core.webdav.WebDavFailureCause
import voice.core.webdav.WebDavRestoreAnalysis
import voice.core.webdav.WebDavRestoreBookState
import voice.core.webdav.WebDavRestoreResult
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import java.util.UUID

sealed interface WebDavBackupUiState {
  data object Idle : WebDavBackupUiState
  data object Busy : WebDavBackupUiState
  data class BackupDone(
    val books: Int,
    val server: String,
    val label: String?,
    val settings: Int = 0,
  ) : WebDavBackupUiState
  data class RestoreDone(
    val restored: Int,
    val total: Int,
    val server: String,
    val label: String?,
    val missingWebDav: Int = 0,
    val settings: Int = 0,
    val warnings: Int = 0,
    val prepared: Int = 0,
    /** One entry per merged book, with the chapter its progress points at. */
    val books: List<RestoredBook> = emptyList(),
    /** Books the restore left alone. */
    val skipped: List<SkippedBook> = emptyList(),
  ) : WebDavBackupUiState
  data object NoServer : WebDavBackupUiState
  data object NoFolder : WebDavBackupUiState
  data object EmptyShelf : WebDavBackupUiState
  data class BooksLoading(val count: Int) : WebDavBackupUiState
  data object NoBackupFile : WebDavBackupUiState
  data object Protected : WebDavBackupUiState
  data object TargetChanged : WebDavBackupUiState
  data class Failed(
    val reason: String?,
    /** HTTP status of a failed write, so the screen can explain a read-only folder. */
    val httpStatus: Int? = null,
    /** A known failure the screen shows translated; [reason] stays as the detail. */
    val cause: WebDavFailureCause? = null,
  ) : WebDavBackupUiState
}

enum class WebDavBackupDialogError { NothingSelected, ExistingListUnavailable, ShelfUnavailable }

data class WebDavBackupViewState(
  val backupState: WebDavBackupUiState = WebDavBackupUiState.Idle,
  val location: WebDavBackupLocation? = null,
  val backupDialog: BackupDialog? = null,
  val restorePicker: RestorePicker? = null,
  val restoreDialog: RestoreDialog? = null,
  val restoreConflictDialog: RestoreConflictDialog? = null,
  val cleanup: Cleanup? = null,
  val noFolderPrompt: Boolean = false,
  val autoSettings: WebDavAutoBackupSettings = WebDavAutoBackupSettings(),
  val autoLabel: String = "",
  val autoState: WebDavAutoBackupState = WebDavAutoBackupState(),
  val autoDialog: Boolean = false,
  val autoFilePicker: Boolean = false,
  val autoBackups: List<WebDavBackupItem> = emptyList(),
  val autoBackupsLoading: Boolean = false,
  val autoBackupsLoaded: Boolean = false,
  val autoBackupsError: Boolean = false,
  val autoTakeoverConfirmation: Boolean = false,
  val pendingAutoLabel: String? = null,
  val autoTakeoverSucceeded: Boolean? = null,
  val autoTakeoverBusy: Boolean = false,
  val books: List<ShelfBackupBook> = emptyList(),
  val booksLoading: Boolean = false,
  val booksError: Boolean = false,
  val autoValidationError: Boolean = false,
) {
  val folder: String
    get() {
      val current = location ?: return ""
      return current.folderUrl.removePrefix(current.serverBaseUrl).ifEmpty { "/" }
    }

  data class Cleanup(
    val location: WebDavBackupLocation? = null,
    val items: List<WebDavBackupItem> = emptyList(),
    val selected: Set<String> = emptySet(),
    val loading: Boolean = false,
    val loadError: Boolean = false,
    val busy: Boolean = false,
    val pending: Set<String> = emptySet(),
    val result: WebDavBackupDeleteResult? = null,
  ) {
    val canDelete: Boolean
      get() = !loading && !loadError && !busy && location != null && selected.isNotEmpty()
  }

  data class BackupDialog(
    val label: String,
    val location: WebDavBackupLocation? = null,
    val existing: List<WebDavBackupItem> = emptyList(),
    val books: List<ShelfBackupBook> = emptyList(),
    val origins: Map<String, BackupBookOrigin> = emptyMap(),
    val booksLoading: Boolean = false,
    val booksError: Boolean = false,
    val allBooks: Boolean = true,
    val selectedBookIds: Set<String> = emptySet(),
    val loadingExisting: Boolean = false,
    val existingLoaded: Boolean = false,
    val existingError: Boolean = false,
    val overwritePending: Boolean = false,
    val error: WebDavBackupDialogError? = null,
  )

  sealed interface RestorePicker {
    data object Loading : RestorePicker
    class Loaded(
      val items: List<WebDavBackupItem>,
      val location: WebDavBackupLocation,
    ) : RestorePicker
    class Failed(
      val reason: String?,
      val cause: WebDavFailureCause? = null,
    ) : RestorePicker
  }

  data class RestoreDialog(
    val snapshot: WebDavBackupSnapshot,
    val allBooks: Boolean = true,
    val selectedBookIds: Set<String> = emptySet(),
    val includeSettings: Boolean = true,
    val error: WebDavBackupDialogError? = null,
    /** What each book of the backup would do here; null while loading or when the check failed. */
    val analysis: WebDavRestoreAnalysis? = null,
    val analysisLoading: Boolean = false,
    /** Where each book came from, so every row can name its folder. */
    val origins: Map<String, BackupBookOrigin> = emptyMap(),
  ) {
    val selectedBookCount: Int
      get() = if (allBooks) snapshot.books.size else snapshot.books.count { it.id in selectedBookIds }

    val canRestore: Boolean
      get() = selectedBookCount > 0 || (includeSettings && snapshot.hasSettings) ||
        (allBooks && snapshot.books.isEmpty() && snapshot.hasBookContent)
  }

  /**
   * Folders the pending restore would bring back next to one this device
   * already has. [merged] holds the ones the user chose to merge instead.
   */
  data class RestoreConflictDialog(
    val snapshot: WebDavBackupSnapshot,
    val scope: WebDavBackupScope,
    val conflicts: List<ShelfBackupFolderConflict>,
    val merged: Set<String> = emptySet(),
  )
}

@AssistedInject
class WebDavBackupViewModel(
  private val backupService: WebDavBackupService,
  private val autoRunner: WebDavAutoBackupRunner,
  private val playerController: PlayerController,
  @CurrentBookStore private val currentBookStore: DataStore<BookId?>,
  dispatcherProvider: DispatcherProvider,
  private val navigator: Navigator,
  private val pendingRestore: PendingRestoreStore,
  @Assisted private val origin: Origin,
) {
  private val scope = MainScope(dispatcherProvider)
  private val backupState = MutableStateFlow<WebDavBackupUiState>(WebDavBackupUiState.Idle)
  private val backupDialog = MutableStateFlow<WebDavBackupViewState.BackupDialog?>(null)
  private val restorePicker = MutableStateFlow<WebDavBackupViewState.RestorePicker?>(null)
  private val restoreDialog = MutableStateFlow<WebDavBackupViewState.RestoreDialog?>(null)
  private val restoreConflictDialog = MutableStateFlow<WebDavBackupViewState.RestoreConflictDialog?>(null)
  private val noFolderPrompt = MutableStateFlow(false)
  private val cleanup = MutableStateFlow<WebDavBackupViewState.Cleanup?>(null)
  private var cleanupGeneration = 0
  private val autoDialog = MutableStateFlow(false)
  private val autoFilePicker = MutableStateFlow(false)

  // Null follows stored settings; empty is an explicitly cleared filename.
  private val autoLabelDraft = MutableStateFlow<String?>(null)
  private val autoSettingsMutex = Mutex()
  private val books = MutableStateFlow<List<ShelfBackupBook>>(emptyList())
  private val booksLoading = MutableStateFlow(false)
  private val booksError = MutableStateFlow(false)
  private var booksGeneration = 0
  private val autoValidationError = MutableStateFlow(false)
  private val autoBackups = MutableStateFlow<List<WebDavBackupItem>>(emptyList())
  private val autoBackupsLoading = MutableStateFlow(false)
  private val autoBackupsLoaded = MutableStateFlow(false)
  private val autoBackupsError = MutableStateFlow(false)
  private val autoTakeoverConfirmation = MutableStateFlow(false)
  private val pendingAutoLabel = MutableStateFlow<String?>(null)
  private val autoTakeoverSucceeded = MutableStateFlow<Boolean?>(null)
  private val autoTakeoverBusy = MutableStateFlow(false)
  private var backupGeneration = 0
  private var restoreGeneration = 0

  @Composable
  fun viewState(): WebDavBackupViewState {
    val state by backupState.collectAsState()
    val location by remember { backupService.location() }.collectAsState(initial = null)
    val dialog by backupDialog.collectAsState()
    val picker by restorePicker.collectAsState()
    val restore by restoreDialog.collectAsState()
    val restoreConflict by restoreConflictDialog.collectAsState()
    val cleaning by cleanup.collectAsState()
    val prompt by noFolderPrompt.collectAsState()
    val settings by remember { autoRunner.settings() }.collectAsState(initial = WebDavAutoBackupSettings())
    val labelDraft by autoLabelDraft.collectAsState()
    val autoState by remember { autoRunner.state() }.collectAsState(initial = WebDavAutoBackupState())
    val autoOpen by autoDialog.collectAsState()
    val autoPickerOpen by autoFilePicker.collectAsState()
    val shelf by books.collectAsState()
    val loading by booksLoading.collectAsState()
    val shelfError by booksError.collectAsState()
    val autoError by autoValidationError.collectAsState()
    val autoFiles by autoBackups.collectAsState()
    val autoFilesLoading by autoBackupsLoading.collectAsState()
    val autoFilesLoaded by autoBackupsLoaded.collectAsState()
    val autoFilesError by autoBackupsError.collectAsState()
    val takeoverConfirmation by autoTakeoverConfirmation.collectAsState()
    val takeoverLabel by pendingAutoLabel.collectAsState()
    val takeoverSucceeded by autoTakeoverSucceeded.collectAsState()
    val takeoverBusy by autoTakeoverBusy.collectAsState()
    return WebDavBackupViewState(
      backupState = state,
      location = location,
      backupDialog = dialog,
      restorePicker = picker,
      restoreDialog = restore,
      restoreConflictDialog = restoreConflict,
      cleanup = cleaning,
      noFolderPrompt = prompt,
      autoSettings = settings,
      autoLabel = labelDraft ?: settings.label.orEmpty(),
      autoState = autoState,
      autoDialog = autoOpen,
      autoFilePicker = autoPickerOpen,
      autoBackups = autoFiles,
      autoBackupsLoading = autoFilesLoading,
      autoBackupsLoaded = autoFilesLoaded,
      autoBackupsError = autoFilesError,
      autoTakeoverConfirmation = takeoverConfirmation,
      pendingAutoLabel = takeoverLabel,
      autoTakeoverSucceeded = takeoverSucceeded,
      autoTakeoverBusy = takeoverBusy,
      books = shelf,
      booksLoading = loading,
      booksError = shelfError,
      autoValidationError = autoError,
    )
  }

  fun openBackupFolder() = navigator.goTo(Destination.WebDavBackupFolder(origin))

  fun openBackupCleanup() {
    if (cleanup.value != null || backupState.value == WebDavBackupUiState.Busy) return
    cleanup.value = WebDavBackupViewState.Cleanup()
    retryBackupCleanup()
  }

  fun retryBackupCleanup() {
    val current = cleanup.value ?: return
    if (current.loading || current.busy || current.pending.isNotEmpty()) return
    val generation = ++cleanupGeneration
    cleanup.value = WebDavBackupViewState.Cleanup(loading = true)
    scope.launch {
      try {
        val location = backupService.currentLocation()
        val result = backupService.backups()
        val currentLocation = backupService.currentLocation()
        if (generation != cleanupGeneration) return@launch
        if (location != null && location == currentLocation && result is WebDavBackupListResult.Success) {
          cleanup.value = WebDavBackupViewState.Cleanup(location = location, items = result.items)
        } else {
          cleanup.value = WebDavBackupViewState.Cleanup(location = location, loadError = true)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        if (generation == cleanupGeneration) cleanup.value = WebDavBackupViewState.Cleanup(loadError = true)
      }
    }
  }

  fun cleanupSelectionChanged(
    fileName: String,
    selected: Boolean,
  ) {
    val current = cleanup.value ?: return
    if (current.loading || current.busy || current.loadError || current.pending.isNotEmpty()) return
    if (current.items.none { it.fileName == fileName }) return
    cleanup.value = current.copy(selected = if (selected) current.selected + fileName else current.selected - fileName)
  }

  fun cleanupSelectAll() {
    val current = cleanup.value ?: return
    if (current.loading || current.busy || current.loadError || current.pending.isNotEmpty()) return
    cleanup.value = current.copy(selected = current.items.map { it.fileName }.toSet())
  }

  fun cleanupClearSelection() {
    val current = cleanup.value ?: return
    if (current.busy || current.pending.isNotEmpty()) return
    cleanup.value = current.copy(selected = emptySet())
  }

  fun requestBackupCleanup(all: Boolean = false) {
    val current = cleanup.value ?: return
    if (current.loading || current.loadError || current.busy || current.location == null || current.pending.isNotEmpty()) return
    val listed = current.items.map { it.fileName }.toSet()
    val requested = if (all) listed else current.selected.intersect(listed)
    if (requested.isNotEmpty()) cleanup.value = current.copy(pending = requested)
  }

  fun dismissBackupCleanupConfirmation() {
    val current = cleanup.value ?: return
    if (!current.busy) cleanup.value = current.copy(pending = emptySet())
  }

  fun confirmBackupCleanup() {
    val current = cleanup.value ?: return
    val location = current.location ?: return
    if (current.busy || current.loading || current.loadError || current.pending.isEmpty()) return
    val requested = current.pending
    val generation = cleanupGeneration
    cleanup.value = current.copy(busy = true, pending = emptySet(), result = null)
    scope.launch {
      val result = try {
        backupService.deleteBackups(requested, location)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        WebDavBackupDeleteResult.Failure("")
      }
      if (generation != cleanupGeneration) return@launch
      val state = cleanup.value ?: return@launch
      val deleted = (result as? WebDavBackupDeleteResult.Completed)?.deleted.orEmpty()
      cleanup.value = state.copy(
        items = state.items.filterNot { it.fileName in deleted },
        // Files without a strong validator are not retryable, so keeping them selected
        // would only invite the user to repeat a delete that can never succeed.
        selected = if (result is WebDavBackupDeleteResult.Completed) result.failed else requested,
        busy = false,
        result = result,
        loadError = result == WebDavBackupDeleteResult.TargetChanged,
      )
    }
  }

  fun dismissBackupCleanup() {
    if (cleanup.value?.busy == true) return
    cleanupGeneration++
    cleanup.value = null
  }

  fun backup() {
    if (backupState.value == WebDavBackupUiState.Busy || backupDialog.value != null) return
    backupState.value = WebDavBackupUiState.Idle
    val generation = ++backupGeneration
    scope.launch {
      try {
        if (!requireTarget()) return@launch
        val location = backupService.currentLocation() ?: return@launch
        loadBooks()
        if (generation != backupGeneration) return@launch
        val localBooks = books.value
        backupDialog.value = WebDavBackupViewState.BackupDialog(
          label = backupService.lastLabel().orEmpty(),
          location = location,
          books = localBooks,
          origins = backupService.origins(localBooks.map(ShelfBackupBook::id)),
          booksLoading = booksLoading.value,
          booksError = booksError.value,
          selectedBookIds = localBooks.map(ShelfBackupBook::id).toSet(),
          loadingExisting = true,
        )
        val result = backupService.backups()
        if (generation != backupGeneration) return@launch
        if (backupService.currentLocation() != location) {
          backupDialog.value = null
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        when (result) {
          is WebDavBackupListResult.Success -> {
            backupDialog.value = backupDialog.value?.copy(
              existing = result.restorable,
              loadingExisting = false,
              existingLoaded = true,
            )
          }
          WebDavBackupListResult.NoServer -> {
            backupDialog.value = null
            backupState.value = WebDavBackupUiState.NoServer
          }
          WebDavBackupListResult.NoFolder -> {
            backupDialog.value = null
            backupState.value = WebDavBackupUiState.NoFolder
          }
          is WebDavBackupListResult.Failure -> {
            backupDialog.value = backupDialog.value?.copy(loadingExisting = false, existingError = true)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (generation == backupGeneration) {
          backupDialog.value = backupDialog.value?.copy(loadingExisting = false, existingError = true)
        }
      }
    }
  }

  fun backupLabelChanged(value: String) {
    backupDialog.value = backupDialog.value?.copy(label = value, overwritePending = false, error = null)
  }

  fun backupAllBooksChanged(value: Boolean) {
    backupDialog.value = backupDialog.value?.copy(allBooks = value, overwritePending = false, error = null)
  }

  fun backupBookChanged(
    id: String,
    checked: Boolean,
  ) {
    backupDialog.value = backupDialog.value?.let { dialog ->
      val current = if (dialog.allBooks) dialog.books.map(ShelfBackupBook::id).toSet() else dialog.selectedBookIds
      dialog.copy(
        selectedBookIds = if (checked) current + id else current - id,
        allBooks = false,
        overwritePending = false,
        error = null,
      )
    }
  }

  fun backupSelectAllBooks() {
    backupDialog.value?.let { dialog ->
      backupDialog.value = dialog.copy(
        selectedBookIds = dialog.books.map(ShelfBackupBook::id).toSet(),
        allBooks = false,
        overwritePending = false,
        error = null,
      )
    }
  }

  fun backupClearBooks() {
    backupDialog.value = backupDialog.value?.copy(
      selectedBookIds = emptySet(),
      allBooks = false,
      overwritePending = false,
      error = null,
    )
  }

  fun dismissBackupDialog() {
    backupGeneration++
    backupDialog.value = null
  }

  fun retryBackupList() {
    val current = backupDialog.value ?: return
    if (current.loadingExisting) return
    val generation = ++backupGeneration
    backupDialog.value = current.copy(
      loadingExisting = true,
      existingLoaded = false,
      existingError = false,
      error = null,
    )
    scope.launch {
      try {
        val location = backupService.currentLocation()
        val result = backupService.backups()
        if (generation != backupGeneration) return@launch
        if (location == null || location != current.location || backupService.currentLocation() != location) {
          backupDialog.value = null
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        when (result) {
          is WebDavBackupListResult.Success -> if (generation == backupGeneration) {
            backupDialog.value = backupDialog.value?.copy(
              existing = result.restorable,
              loadingExisting = false,
              existingLoaded = true,
              existingError = false,
            )
          }
          else -> if (generation == backupGeneration) {
            backupDialog.value = backupDialog.value?.copy(loadingExisting = false, existingError = true)
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        if (generation == backupGeneration) {
          backupDialog.value = backupDialog.value?.copy(loadingExisting = false, existingError = true)
        }
      }
    }
  }

  fun confirmBackup() {
    val dialog = backupDialog.value ?: return
    val label = WebDavBackup.normalizedLabel(dialog.label)
    val selected = if (dialog.allBooks) BackupBookSelection.All else BackupBookSelection.Only(dialog.selectedBookIds)
    val backupScope = WebDavBackupScope(selected, settings = false)
    if (dialog.booksError) {
      // An unreadable shelf looks like an empty one here. Writing now would either
      // fail late or replace a good backup with a scope the user never saw.
      backupDialog.value = dialog.copy(error = WebDavBackupDialogError.ShelfUnavailable)
      return
    }
    if (!dialog.existingLoaded || dialog.loadingExisting || dialog.existingError) {
      backupDialog.value = dialog.copy(error = WebDavBackupDialogError.ExistingListUnavailable)
      return
    }
    if (backupScope.isEmpty) {
      backupDialog.value = dialog.copy(error = WebDavBackupDialogError.NothingSelected)
      return
    }
    val targetFile = WebDavBackup.fileName(label)
    val fileExists = dialog.existing.any { it.fileName == targetFile }
    // The unnamed backup is the shared "latest progress" snapshot every device
    // writes, so replacing it is the normal path and needs no confirmation. A
    // labelled backup is a snapshot the user chose to keep, so replacing that
    // one is worth a stop.
    if (label != null && fileExists && !dialog.overwritePending) {
      backupDialog.value = dialog.copy(overwritePending = true)
      return
    }
    val generation = ++backupGeneration
    backupDialog.value = null
    performBackup(label, backupScope, generation, dialog.copy(overwritePending = fileExists))
  }

  private fun performBackup(
    label: String?,
    backupScope: WebDavBackupScope,
    generation: Int,
    dialog: WebDavBackupViewState.BackupDialog,
  ) {
    if (backupState.value == WebDavBackupUiState.Busy) return
    backupState.value = WebDavBackupUiState.Busy
    scope.launch {
      try {
        val location = dialog.location
        if (location == null || backupService.currentLocation() != location) {
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        backupState.value = when (val result = backupService.backup(label, backupScope, location, dialog.overwritePending)) {
          is WebDavBackupResult.Success -> {
            backupService.rememberLabel(result.label)
            WebDavBackupUiState.BackupDone(result.bookCount, result.serverName, result.label, result.settingsCount)
          }
          WebDavBackupResult.NoServer -> WebDavBackupUiState.NoServer
          WebDavBackupResult.NoFolder -> WebDavBackupUiState.NoFolder
          WebDavBackupResult.EmptyShelf -> WebDavBackupUiState.EmptyShelf
          is WebDavBackupResult.BooksLoading -> WebDavBackupUiState.BooksLoading(result.count)
          is WebDavBackupResult.Protected -> WebDavBackupUiState.Protected
          is WebDavBackupResult.Failure -> WebDavBackupUiState.Failed(result.reason, result.httpStatus, result.cause)
        }
      } catch (e: CancellationException) {
        if (generation == backupGeneration) backupState.value = WebDavBackupUiState.Idle
        throw e
      } catch (e: Exception) {
        if (generation == backupGeneration) backupState.value = WebDavBackupUiState.Failed(e.message)
      }
    }
  }

  /** Closes the restore result sheet without touching what the restore wrote. */
  fun dismissRestoreResult() {
    if (backupState.value is WebDavBackupUiState.RestoreDone) {
      backupState.value = WebDavBackupUiState.Idle
    }
  }

  fun restore() {
    if (backupState.value == WebDavBackupUiState.Busy || restorePicker.value != null) return
    backupState.value = WebDavBackupUiState.Idle
    val generation = ++restoreGeneration
    scope.launch {
      try {
        if (!requireTarget() || generation != restoreGeneration) return@launch
        val location = backupService.currentLocation() ?: return@launch
        restorePicker.value = WebDavBackupViewState.RestorePicker.Loading
        val result = backupService.backups()
        if (generation != restoreGeneration) return@launch
        if (backupService.currentLocation() != location) {
          restorePicker.value = null
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        val picker = when (result) {
          is WebDavBackupListResult.Success -> WebDavBackupViewState.RestorePicker.Loaded(result.restorable, location)
          WebDavBackupListResult.NoServer -> {
            backupState.value = WebDavBackupUiState.NoServer
            null
          }
          WebDavBackupListResult.NoFolder -> {
            backupState.value = WebDavBackupUiState.NoFolder
            null
          }
          is WebDavBackupListResult.Failure -> WebDavBackupViewState.RestorePicker.Failed(result.reason, result.cause)
        }
        if (generation == restoreGeneration) restorePicker.value = picker
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (generation == restoreGeneration) {
          restorePicker.value = WebDavBackupViewState.RestorePicker.Failed(e.message)
        }
      }
    }
  }

  fun dismissRestorePicker() {
    restoreGeneration++
    restorePicker.value = null
  }

  fun restoreBackup(fileName: String) {
    if (backupState.value == WebDavBackupUiState.Busy) return
    val picker = restorePicker.value as? WebDavBackupViewState.RestorePicker.Loaded ?: return
    if (picker.items.none { it.fileName == fileName }) return
    val generation = ++restoreGeneration
    restorePicker.value = null
    backupState.value = WebDavBackupUiState.Busy
    scope.launch {
      try {
        if (backupService.currentLocation() != picker.location) {
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        when (val result = backupService.readFile(fileName, picker.location)) {
          is WebDavBackupReadResult.Success -> if (generation == restoreGeneration) {
            backupState.value = WebDavBackupUiState.Idle
            pendingRestore.clear()
            restoreDialog.value = WebDavBackupViewState.RestoreDialog(
              snapshot = result.snapshot,
              selectedBookIds = result.snapshot.books.map(ShelfBackupBook::id).toSet(),
              includeSettings = result.snapshot.hasSettings,
              analysisLoading = true,
            )
            // Read-only: nothing is written, and a failure only drops the hints.
            analyzeInto(result.snapshot)
          }
          WebDavBackupReadResult.NoServer -> if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.NoServer
          WebDavBackupReadResult.NoFolder -> if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.NoFolder
          WebDavBackupReadResult.NoBackupFile -> if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.NoBackupFile
          is WebDavBackupReadResult.Failure -> if (generation == restoreGeneration) {
            backupState.value = WebDavBackupUiState.Failed(result.reason, cause = result.cause)
          }
        }
      } catch (e: CancellationException) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Idle
        throw e
      } catch (e: Exception) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Failed(e.message)
      }
    }
  }

  fun restoreBookChanged(
    id: String,
    checked: Boolean,
  ) {
    restoreDialog.value = restoreDialog.value?.let { dialog ->
      val current = if (dialog.allBooks) dialog.snapshot.books.map(ShelfBackupBook::id).toSet() else dialog.selectedBookIds
      dialog.copy(
        selectedBookIds = if (checked) current + id else current - id,
        allBooks = false,
        error = null,
      )
    }
  }

  fun restoreSelectAllBooks() {
    restoreDialog.value?.let { dialog ->
      restoreDialog.value = dialog.copy(
        selectedBookIds = dialog.snapshot.books.map(ShelfBackupBook::id).toSet(),
        allBooks = true,
        error = null,
      )
    }
  }

  fun restoreClearBooks() {
    restoreDialog.value = restoreDialog.value?.copy(
      selectedBookIds = emptySet(),
      allBooks = false,
      error = null,
    )
  }

  fun restoreIncludeSettingsChanged(value: Boolean) {
    restoreDialog.value = restoreDialog.value?.copy(includeSettings = value, error = null)
  }

  fun dismissRestoreDialog() {
    restoreGeneration++
    restoreDialog.value = null
    pendingRestore.clear()
  }

  /** Opens the screen that can unblock [bookId]; a blocker without one is ignored. */
  fun openRestoreBlocker(bookId: String) {
    val dialog = restoreDialog.value ?: return
    val blocked = dialog.analysis?.stateOf(bookId) as? WebDavRestoreBookState.Blocked ?: return
    val destination = restoreBlockerDestination(blocked, origin) ?: return
    // This screen is disposed while the fix destination is on top, so the dialog
    // is parked here and rebuilt when the user comes back.
    pendingRestore.put(dialog)
    navigator.goTo(destination)
  }

  /**
   * Rebuilds the dialog parked by [openRestoreBlocker], then re-runs the
   * read-only check so the hints match what the user just changed. A failed
   * check keeps the previous result instead of clearing every chip.
   */
  fun onScreenEntered() {
    val current = restoreDialog.value
    if (current == null) {
      val pending = pendingRestore.current() ?: return
      restoreDialog.value = pending.copy(analysisLoading = true, error = null)
      analyzeInto(pending.snapshot)
      return
    }
    if (current.analysisLoading) return
    analyzeInto(current.snapshot)
  }

  private fun analyzeInto(snapshot: WebDavBackupSnapshot) {
    scope.launch {
      val analysis = try {
        backupService.analyze(snapshot)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        null
      }
      val origins = try {
        backupService.origins(snapshot.books.map(ShelfBackupBook::id))
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        emptyMap()
      }
      val dialog = restoreDialog.value
      if (dialog?.snapshot === snapshot) {
        restoreDialog.value = dialog.copy(
          analysis = analysis ?: dialog.analysis,
          analysisLoading = false,
          origins = origins,
        )
      }
    }
  }

  fun dismissRestoreConflictDialog() {
    restoreGeneration++
    restoreConflictDialog.value = null
  }

  fun restoreConflictMergeChanged(
    backupFolderId: String,
    merge: Boolean,
  ) {
    restoreConflictDialog.value = restoreConflictDialog.value?.let { dialog ->
      dialog.copy(merged = if (merge) dialog.merged + backupFolderId else dialog.merged - backupFolderId)
    }
  }

  fun confirmRestore() {
    val dialog = restoreDialog.value ?: return
    val selected = if (dialog.allBooks) BackupBookSelection.All else BackupBookSelection.Only(dialog.selectedBookIds)
    val restoreScope = WebDavBackupScope(selected, dialog.includeSettings && dialog.snapshot.hasSettings)
    if (!dialog.canRestore) {
      restoreDialog.value = dialog.copy(error = WebDavBackupDialogError.NothingSelected)
      return
    }
    val generation = ++restoreGeneration
    pendingRestore.clear()
    restoreDialog.value = null
    backupState.value = WebDavBackupUiState.Busy
    scope.launch {
      try {
        val sourceLocation = dialog.snapshot.sourceLocation
        if (sourceLocation != null && backupService.currentLocation() != sourceLocation) {
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        // A folder the backup knows but this device does not is asked about
        // before anything is written, so it never comes back as a twin.
        val conflicts = backupService.restoreConflicts(dialog.snapshot, restoreScope)
        if (generation != restoreGeneration) return@launch
        if (conflicts.isNotEmpty()) {
          backupState.value = WebDavBackupUiState.Idle
          restoreConflictDialog.value = WebDavBackupViewState.RestoreConflictDialog(
            snapshot = dialog.snapshot,
            scope = restoreScope,
            conflicts = conflicts,
          )
          return@launch
        }
        performRestore(dialog.snapshot, restoreScope, emptyMap(), generation)
      } catch (e: CancellationException) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Idle
        throw e
      } catch (e: Exception) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Failed(e.message)
      }
    }
  }

  fun confirmRestoreConflicts() {
    val dialog = restoreConflictDialog.value ?: return
    val generation = ++restoreGeneration
    restoreConflictDialog.value = null
    backupState.value = WebDavBackupUiState.Busy
    val merges = dialog.conflicts
      .filter { it.backupFolderId in dialog.merged }
      .associate { it.backupFolderId to it.localFolderId }
    scope.launch {
      try {
        val sourceLocation = dialog.snapshot.sourceLocation
        if (sourceLocation != null && backupService.currentLocation() != sourceLocation) {
          backupState.value = WebDavBackupUiState.TargetChanged
          return@launch
        }
        performRestore(dialog.snapshot, dialog.scope, merges, generation)
      } catch (e: CancellationException) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Idle
        throw e
      } catch (e: Exception) {
        if (generation == restoreGeneration) backupState.value = WebDavBackupUiState.Failed(e.message)
      }
    }
  }

  /**
   * A restore writes the persisted chapter and position of its books. If the
   * player still holds one of them, its next position tick would write the
   * pre-restore values back, so that session is stopped before the restore
   * starts. Online books additionally get a session reset from the source
   * service; stopping here covers local, WebDAV and cloud books.
   */
  private suspend fun stopPlaybackIfRestored(
    snapshot: WebDavBackupSnapshot,
    restoreScope: WebDavBackupScope,
  ) {
    val selection = restoreScope.books ?: return
    val bookId = currentBookStore.data.first() ?: return
    if (snapshot.books.none { it.id == bookId.value } || !selection.includes(bookId.value)) return
    playerController.stopIfCurrent(bookId)
  }

  private suspend fun performRestore(
    snapshot: WebDavBackupSnapshot,
    restoreScope: WebDavBackupScope,
    folderMerges: Map<String, String>,
    generation: Int,
  ) {
    stopPlaybackIfRestored(snapshot, restoreScope)
    val state = when (val result = backupService.restore(snapshot, restoreScope, folderMerges)) {
      is WebDavRestoreResult.Success -> WebDavBackupUiState.RestoreDone(
        restored = result.restored,
        total = result.total,
        server = result.serverName,
        label = result.label,
        missingWebDav = result.missingWebDav,
        settings = result.settingsRestored,
        warnings = result.warnings.size,
        prepared = result.prepared,
        books = result.books,
        skipped = result.skipped,
      )
      WebDavRestoreResult.NoServer -> WebDavBackupUiState.NoServer
      WebDavRestoreResult.NoFolder -> WebDavBackupUiState.NoFolder
      WebDavRestoreResult.NoBackupFile -> WebDavBackupUiState.NoBackupFile
      is WebDavRestoreResult.Failure -> WebDavBackupUiState.Failed(result.reason, cause = result.cause)
    }
    if (generation == restoreGeneration) backupState.value = state
  }

  private var autoPickerGeneration = 0
  private var autoBackupsLocation: WebDavBackupLocation? = null
  private var pendingAutoFileName: String? = null

  fun openAutoSettings() {
    if (autoDialog.value || autoTakeoverBusy.value) return
    autoDialog.value = true
    autoTakeoverSucceeded.value = null
    retryAutoBooks()
  }

  fun retryAutoBooks() {
    if (!autoDialog.value || booksLoading.value) return
    val generation = ++booksGeneration
    booksLoading.value = true
    booksError.value = false
    scope.launch { loadBooks(generation) }
  }

  fun openAutoBackupPicker() {
    if (!autoDialog.value || autoFilePicker.value || autoTakeoverBusy.value) return
    autoFilePicker.value = true
    autoTakeoverSucceeded.value = null
    retryAutoBackupList()
  }

  private suspend fun loadAutoBackups(generation: Int) {
    if (generation != autoPickerGeneration) return
    try {
      val location = backupService.currentLocation()
      val result = backupService.backups()
      if (generation != autoPickerGeneration) return
      if (location == null || backupService.currentLocation() != location) {
        autoBackupsError.value = true
        return
      }
      when (result) {
        is WebDavBackupListResult.Success -> if (generation == autoPickerGeneration) {
          autoBackupsLocation = location
          autoBackups.value = result.restorable
          autoBackupsLoaded.value = true
        }
        else -> if (generation == autoPickerGeneration) {
          autoBackupsError.value = true
        }
      }
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      if (generation == autoPickerGeneration) autoBackupsError.value = true
    } finally {
      if (generation == autoPickerGeneration) autoBackupsLoading.value = false
    }
  }

  fun retryAutoBackupList() {
    if (!autoDialog.value || !autoFilePicker.value || autoBackupsLoading.value || autoTakeoverBusy.value) return
    val generation = ++autoPickerGeneration
    autoBackupsLocation = null
    autoBackups.value = emptyList()
    autoBackupsLoaded.value = false
    autoBackupsError.value = false
    autoBackupsLoading.value = true
    scope.launch { loadAutoBackups(generation) }
  }

  fun dismissAutoBackupPicker() {
    if (autoTakeoverBusy.value) return
    closeAutoBackupPicker()
  }

  private fun closeAutoBackupPicker() {
    autoPickerGeneration++
    autoFilePicker.value = false
    autoBackupsLocation = null
    autoBackups.value = emptyList()
    autoBackupsLoaded.value = false
    autoBackupsError.value = false
    autoBackupsLoading.value = false
    autoTakeoverConfirmation.value = false
    pendingAutoLabel.value = null
    pendingAutoFileName = null
  }

  fun dismissAutoSettings() {
    if (autoTakeoverBusy.value) return
    closeAutoBackupPicker()
    booksGeneration++
    booksLoading.value = false
    autoDialog.value = false
  }

  fun selectAutoBackup(fileName: String) {
    if (!autoDialog.value || !autoFilePicker.value || autoTakeoverBusy.value || !autoBackupsLoaded.value) return
    val item = autoBackups.value.singleOrNull { it.fileName == fileName } ?: return
    pendingAutoFileName = item.fileName
    pendingAutoLabel.value = item.label
    autoTakeoverSucceeded.value = null
    autoTakeoverConfirmation.value = true
  }

  fun dismissAutoTakeoverConfirmation() {
    if (autoTakeoverBusy.value) return
    autoTakeoverConfirmation.value = false
    pendingAutoLabel.value = null
    pendingAutoFileName = null
  }

  fun confirmAutoTakeover() {
    if (!autoDialog.value || !autoFilePicker.value || !autoTakeoverConfirmation.value || autoTakeoverBusy.value) return
    val fileName = pendingAutoFileName ?: return
    val location = autoBackupsLocation ?: return
    autoTakeoverBusy.value = true
    autoValidationError.value = false
    scope.launch {
      try {
        val outcome = autoSettingsMutex.withLock {
          if (backupService.currentLocation() != location) {
            autoBackupsLoaded.value = false
            autoBackupsError.value = true
            autoTakeoverConfirmation.value = false
            return@withLock WebDavAutoBackupOutcome.Failed
          }
          val current = autoRunner.currentSettings()
          if (current.scope.isEmpty) return@withLock WebDavAutoBackupOutcome.NothingSelected
          autoRunner.takeOver(fileName, location)
        }
        autoTakeoverSucceeded.value = outcome == WebDavAutoBackupOutcome.Uploaded
        autoValidationError.value = outcome != WebDavAutoBackupOutcome.Uploaded
        if (outcome == WebDavAutoBackupOutcome.Uploaded) {
          autoLabelDraft.value = WebDavBackup.labelOf(fileName).orEmpty()
          closeAutoBackupPicker()
        } else {
          autoTakeoverConfirmation.value = false
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        autoTakeoverSucceeded.value = false
        autoValidationError.value = true
      } finally {
        autoTakeoverBusy.value = false
      }
    }
  }

  fun autoEnabledChanged(enabled: Boolean) {
    if (!enabled) {
      updateAutoSettings(allowEmpty = true) { it.copy(enabled = false) }
      return
    }
    scope.launch {
      try {
        autoSettingsMutex.withLock {
          if (!requireTarget()) return@withLock
          val current = autoRunner.currentSettings()
          if (!current.allBooks) {
            loadBooks()
          }
          val valid = current.allBooks || (
            !booksError.value && current.bookIds.isNotEmpty() &&
              books.value.map(ShelfBackupBook::id).toSet().containsAll(current.bookIds)
            )
          if (!valid) {
            autoValidationError.value = true
            autoDialog.value = true
            return@withLock
          }
          val draft = autoLabelDraft.value
          val stableLabel = if (draft != null) {
            WebDavBackup.normalizedLabel(draft)
          } else {
            current.label ?: if (!current.configured) {
              "Auto-${Build.MODEL}-${UUID.randomUUID().toString().take(8)}"
            } else {
              null
            }
          }
          autoRunner.updateSettings {
            it.copy(enabled = true, configured = true, label = stableLabel)
          }
          if (autoLabelDraft.value == null) autoLabelDraft.value = stableLabel.orEmpty()
          autoValidationError.value = false
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        autoValidationError.value = true
      }
    }
  }

  fun autoLabelChanged(value: String) {
    if (autoTakeoverBusy.value) return
    autoLabelDraft.value = value
    updateAutoSettings { it.copy(label = WebDavBackup.normalizedLabel(value)) }
  }
  fun autoBooksChanged(
    allBooks: Boolean,
    bookIds: Set<String>,
  ) = updateAutoSettings {
    it.copy(allBooks = allBooks, bookIds = bookIds)
  }

  private fun updateAutoSettings(
    allowEmpty: Boolean = false,
    transform: (WebDavAutoBackupSettings) -> WebDavAutoBackupSettings,
  ) {
    scope.launch {
      try {
        autoSettingsMutex.withLock {
          autoRunner.updateSettings { current ->
            val next = transform(current)
            require(allowEmpty || !next.scope.isEmpty)
            next
          }
          autoValidationError.value = false
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        autoValidationError.value = true
      }
    }
  }

  fun dismissNoFolderPrompt() {
    noFolderPrompt.value = false
  }
  fun pickFolderFromPrompt() {
    noFolderPrompt.value = false
    navigator.goTo(Destination.WebDavBackupFolder(origin))
  }
  fun back() = navigator.goBack()

  private suspend fun loadBooks(generation: Int = ++booksGeneration) {
    if (generation != booksGeneration) return
    booksLoading.value = true
    booksError.value = false
    try {
      val loaded = backupService.localBooks()
      if (generation == booksGeneration) books.value = loaded
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      if (generation == booksGeneration) {
        books.value = emptyList()
        booksError.value = true
      }
    } finally {
      if (generation == booksGeneration) booksLoading.value = false
    }
  }

  private suspend fun requireTarget(): Boolean {
    return when (backupService.targetStatus()) {
      WebDavBackupTargetStatus.Ready -> true
      WebDavBackupTargetStatus.NoServer -> {
        backupState.value = WebDavBackupUiState.NoServer
        false
      }
      WebDavBackupTargetStatus.NoFolder -> {
        noFolderPrompt.value = true
        false
      }
    }
  }

  @AssistedFactory
  interface Factory {
    fun create(origin: Origin): WebDavBackupViewModel
  }
}
