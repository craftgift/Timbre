package voice.features.webdav

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import voice.core.common.rootGraphAs
import voice.core.data.backup.BackupBookOrigin
import voice.core.ui.icons.VoiceIcons
import voice.core.webdav.WebDavAutoBackupOutcome
import voice.core.webdav.WebDavBackup
import voice.core.webdav.WebDavFailureCause
import voice.navigation.Destination
import voice.navigation.NavEntryProvider
import voice.navigation.Origin
import voice.core.strings.R as StringsR

@ContributesTo(AppScope::class)
interface WebDavBackupGraph {
  val webDavBackupViewModelFactory: WebDavBackupViewModel.Factory
}

@ContributesTo(AppScope::class)
interface WebDavBackupProvider {
  @Provides
  @IntoSet
  fun webDavBackupNavEntryProvider(): NavEntryProvider<*> = NavEntryProvider<Destination.WebDavBackup> { key ->
    NavEntry(key) { WebDavBackupScreen(origin = key.origin) }
  }
}

@Composable
fun WebDavBackupScreen(origin: Origin) {
  val viewModel = retain(origin.name) {
    rootGraphAs<WebDavBackupGraph>().webDavBackupViewModelFactory.create(origin)
  }
  WebDavBackupView(viewState = viewModel.viewState(), listener = viewModel)
}

@Suppress("ktlint:compose:vm-forwarding-check")
@Composable
private fun WebDavBackupView(
  viewState: WebDavBackupViewState,
  listener: WebDavBackupViewModel,
) {
  // Re-entering this screen means the user may have just fixed a source in
  // another destination; rebuild the parked dialog and refresh its hints.
  LaunchedEffect(Unit) { listener.onScreenEntered() }
  viewState.cleanup?.let { cleanup ->
    WebDavBackupCleanupScreen(cleanup, viewState.autoSettings, listener)
    return
  }
  if (viewState.autoDialog) {
    WebDavAutoBackupSettings(viewState, listener)
    if (viewState.autoTakeoverConfirmation) {
      AutoTakeoverDialog(
        label = viewState.pendingAutoLabel,
        defaultLabel = stringResource(StringsR.string.webdav_backup_default_label),
        busy = viewState.autoTakeoverBusy,
        onConfirm = listener::confirmAutoTakeover,
        onDismiss = listener::dismissAutoTakeoverConfirmation,
      )
    }
    if (viewState.noFolderPrompt) {
      NoFolderDialog(listener::pickFolderFromPrompt, listener::dismissNoFolderPrompt)
    }
    return
  }
  viewState.restoreConflictDialog?.let { dialog ->
    WebDavRestoreConflictScreen(
      dialog = dialog,
      onMergeChange = listener::restoreConflictMergeChanged,
      onConfirm = listener::confirmRestoreConflicts,
      onDismiss = listener::dismissRestoreConflictDialog,
    )
    return
  }
  viewState.restoreDialog?.let { dialog ->
    WebDavRestoreScreen(
      dialog = dialog,
      onBookChange = listener::restoreBookChanged,
      onSelectAll = listener::restoreSelectAllBooks,
      onClear = listener::restoreClearBooks,
      onSettingsChange = listener::restoreIncludeSettingsChanged,
      onConfirm = listener::confirmRestore,
      onDismiss = listener::dismissRestoreDialog,
      onFixBlocker = listener::openRestoreBlocker,
    )
    return
  }
  val busy = viewState.backupState == WebDavBackupUiState.Busy
  val location = viewState.location
  val folderSummary = if (location == null) {
    stringResource(StringsR.string.webdav_backup_folder_not_set)
  } else {
    "${location.serverName} · ${viewState.folder}"
  }
  val status = webDavBackupMessage(viewState.backupState)
  val restoreDone = viewState.backupState as? WebDavBackupUiState.RestoreDone
  if (restoreDone != null) {
    RestoreResultDialog(state = restoreDone, onDismiss = listener::dismissRestoreResult)
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(StringsR.string.webdav_section_backup)) },
        navigationIcon = {
          androidx.compose.material3.IconButton(onClick = listener::back) {
            androidx.compose.material3.Icon(
              imageVector = VoiceIcons.ArrowBack,
              contentDescription = stringResource(StringsR.string.common_action_close),
            )
          }
        },
      )
    },
  ) { contentPadding ->
    LazyColumn(contentPadding = contentPadding) {
      item {
        SettingRow(
          icon = VoiceIcons.Folder,
          title = stringResource(StringsR.string.webdav_backup_folder_title),
          subtitle = folderSummary,
          onClick = listener::openBackupFolder,
        )
      }
      if (location != null && viewState.folder == "/") {
        item {
          Text(
            text = stringResource(StringsR.string.webdav_backup_folder_root_hint),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
          )
        }
      }
      item {
        ListItem(
          modifier = Modifier.clickable(onClick = listener::openAutoSettings),
          leadingContent = { androidx.compose.material3.Icon(VoiceIcons.Settings, contentDescription = null) },
          supportingContent = { Text(stringResource(StringsR.string.webdav_auto_configure_summary)) },
          trailingContent = { androidx.compose.material3.Icon(VoiceIcons.ChevronRight, contentDescription = null) },
        ) {
          Text(stringResource(StringsR.string.webdav_auto_configure))
        }
      }
      item {
        SettingRow(
          icon = VoiceIcons.Sync,
          title = stringResource(StringsR.string.settings_webdav_backup_title),
          subtitle = stringResource(StringsR.string.settings_webdav_backup_summary),
          onClick = listener::backup,
          enabled = !busy,
        )
      }
      item {
        SettingRow(
          icon = VoiceIcons.History,
          title = stringResource(StringsR.string.settings_webdav_restore_title),
          subtitle = stringResource(StringsR.string.settings_webdav_restore_summary),
          onClick = listener::restore,
          enabled = !busy,
        )
      }
      item {
        SettingRow(
          icon = VoiceIcons.Delete,
          title = stringResource(StringsR.string.webdav_cleanup_title),
          subtitle = stringResource(StringsR.string.webdav_cleanup_summary),
          onClick = listener::openBackupCleanup,
          enabled = !busy,
        )
      }
      status?.let { message ->
        item {
          Text(message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
        }
      }
      if (restoreDone?.missingWebDav ?: 0 > 0) {
        item {
          Text(
            stringResource(StringsR.string.settings_webdav_restore_missing_webdav, restoreDone!!.missingWebDav),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
          )
        }
      }
      item {
        AutoBackupRow(
          enabled = viewState.autoSettings.enabled,
          summary = autoSummary(viewState),
          onToggle = listener::autoEnabledChanged,
        )
      }
    }
  }

  viewState.backupDialog?.let { dialog ->
    BackupDialog(
      dialog = dialog,
      onLabelChange = listener::backupLabelChanged,
      onAllBooksChange = listener::backupAllBooksChanged,
      onBookChange = listener::backupBookChanged,
      onSelectAll = listener::backupSelectAllBooks,
      onClear = listener::backupClearBooks,
      onRetryExisting = listener::retryBackupList,
      onConfirm = listener::confirmBackup,
      onDismiss = listener::dismissBackupDialog,
    )
  }
  viewState.restorePicker?.let { picker ->
    RestorePickerDialog(picker, listener::restoreBackup, listener::dismissRestorePicker)
  }
  if (viewState.noFolderPrompt) {
    NoFolderDialog(listener::pickFolderFromPrompt, listener::dismissNoFolderPrompt)
  }
}

@Composable
private fun AutoBackupRow(
  enabled: Boolean,
  summary: String,
  onToggle: (Boolean) -> Unit,
) {
  ListItem(
    modifier = Modifier.toggleable(enabled, role = Role.Switch, onValueChange = onToggle),
    leadingContent = { androidx.compose.material3.Icon(VoiceIcons.Sync, contentDescription = null) },
    supportingContent = { Text(summary) },
    trailingContent = { Switch(checked = enabled, onCheckedChange = null) },
  ) {
    Text(stringResource(StringsR.string.webdav_auto_title))
  }
}

@Composable
private fun BackupDialog(
  dialog: WebDavBackupViewState.BackupDialog,
  onLabelChange: (String) -> Unit,
  onAllBooksChange: (Boolean) -> Unit,
  onBookChange: (String, Boolean) -> Unit,
  onSelectAll: () -> Unit,
  onClear: () -> Unit,
  onRetryExisting: () -> Unit,
  onConfirm: () -> Unit,
  onDismiss: () -> Unit,
) {
  val selectedCount = dialog.books.count { dialog.allBooks || it.id in dialog.selectedBookIds }
  AlertDialog(
    modifier = Modifier.safeDrawingPadding().widthIn(max = 560.dp).fillMaxWidth(0.94f),
    properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    onDismissRequest = onDismiss,
    title = { Text(stringResource(StringsR.string.settings_webdav_backup_title)) },
    text = {
      Column(modifier = Modifier.heightIn(max = 460.dp)) {
        LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
          item(key = "label") {
            OutlinedTextField(
              value = dialog.label,
              onValueChange = onLabelChange,
              singleLine = true,
              label = { Text(stringResource(StringsR.string.webdav_backup_dialog_title)) },
              placeholder = { Text(stringResource(StringsR.string.webdav_backup_dialog_hint)) },
              supportingText = { Text(stringResource(StringsR.string.webdav_backup_dialog_note)) },
              modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
            )
          }
          item(key = "scope") {
            ScopeHeader(
              allBooks = dialog.allBooks,
              selectedCount = selectedCount,
              totalCount = dialog.books.size,
              onAllBooksChange = onAllBooksChange,
              onSelectAll = onSelectAll,
              onClear = onClear,
            )
          }
          items(dialog.books, key = { "book:${it.id}" }) { book ->
            CheckRow(
              checked = dialog.allBooks || book.id in dialog.selectedBookIds,
              title = book.name,
              subtitle = book.author,
              origin = dialog.origins[book.id]?.originLabel(),
              onCheckedChange = { onBookChange(book.id, it) },
            )
          }
          if (dialog.booksLoading) {
            item(key = "booksLoading") {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(vertical = 12.dp),
              ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(
                  stringResource(StringsR.string.webdav_backup_books_loading),
                  style = MaterialTheme.typography.bodySmall,
                )
              }
            }
          } else if (dialog.booksError) {
            item(key = "booksError") {
              Text(
                stringResource(StringsR.string.webdav_backup_shelf_unavailable),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 12.dp),
              )
            }
          } else if (dialog.books.isEmpty()) {
            item(key = "booksEmpty") {
              Text(
                stringResource(StringsR.string.settings_webdav_backup_empty_shelf),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 12.dp),
              )
            }
          }
          if (dialog.loadingExisting) {
            item(key = "existingLoading") {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(top = 16.dp),
              ) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(stringResource(StringsR.string.webdav_backup_existing_loading), style = MaterialTheme.typography.bodySmall)
              }
            }
          } else if (dialog.existingError || !dialog.existingLoaded) {
            item(key = "existingError") {
              Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
                Text(
                  stringResource(StringsR.string.webdav_backup_list_unavailable),
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.error,
                  modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRetryExisting) { Text(stringResource(StringsR.string.common_error_generic_retry)) }
              }
            }
          } else if (dialog.existing.isNotEmpty()) {
            item(key = "existingHeader") {
              HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
              Text(
                stringResource(StringsR.string.webdav_backup_existing_title),
                style = MaterialTheme.typography.titleSmall,
              )
              Text(
                stringResource(StringsR.string.webdav_auto_existing_safety),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
              )
            }
            items(dialog.existing, key = { "backup:${it.fileName}" }) { item ->
              ChoiceRow(
                title = item.label ?: stringResource(StringsR.string.webdav_backup_default_label),
                subtitle = backupMeta(item.lastModified, item.size),
                selected = WebDavBackup.normalizedLabel(dialog.label) == item.label,
                showDivider = item != dialog.existing.last(),
                onClick = { onLabelChange(item.label.orEmpty()) },
              )
            }
          }
        }
        if (dialog.overwritePending) {
          Text(
            stringResource(
              StringsR.string.webdav_backup_overwrite_warning,
              WebDavBackup.normalizedLabel(dialog.label).orEmpty(),
            ),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 12.dp),
          )
        }
        dialog.error?.let { error ->
          val message = when (error) {
            WebDavBackupDialogError.NothingSelected -> stringResource(StringsR.string.webdav_backup_books_required)
            WebDavBackupDialogError.ExistingListUnavailable -> stringResource(StringsR.string.webdav_backup_list_unavailable)
            WebDavBackupDialogError.ShelfUnavailable -> stringResource(StringsR.string.webdav_backup_shelf_unavailable)
          }
          Text(
            message,
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 12.dp),
          )
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onConfirm,
        enabled = dialog.existingLoaded && !dialog.loadingExisting && !dialog.existingError && !dialog.booksError,
      ) {
        Text(
          stringResource(
            if (dialog.overwritePending) {
              StringsR.string.webdav_backup_overwrite_confirm
            } else {
              StringsR.string.webdav_backup_dialog_confirm
            },
          ),
        )
      }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(StringsR.string.common_action_cancel)) } },
  )
}

@Composable
private fun RestorePickerDialog(
  picker: WebDavBackupViewState.RestorePicker,
  onSelect: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(StringsR.string.webdav_restore_picker_title)) },
    text = {
      when (picker) {
        WebDavBackupViewState.RestorePicker.Loading -> CircularProgressIndicator()
        is WebDavBackupViewState.RestorePicker.Failed -> Text(
          picker.cause?.let { failureCauseMessage(it) }
            ?: picker.reason
            ?: stringResource(StringsR.string.webdav_restore_picker_failed),
        )
        is WebDavBackupViewState.RestorePicker.Loaded -> {
          if (picker.items.isEmpty()) {
            Text(stringResource(StringsR.string.webdav_restore_picker_empty))
          } else {
            LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
              items(picker.items, key = { it.fileName }) { item ->
                ChoiceRow(
                  title = item.label ?: stringResource(StringsR.string.webdav_backup_default_label),
                  subtitle = backupMeta(item.lastModified, item.size),
                  selected = false,
                  showDivider = item != picker.items.last(),
                  onClick = { onSelect(item.fileName) },
                )
              }
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(StringsR.string.common_action_cancel)) } },
  )
}

@Composable
private fun AutoTakeoverDialog(
  label: String?,
  defaultLabel: String,
  busy: Boolean,
  onConfirm: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(StringsR.string.webdav_auto_takeover_title)) },
    text = {
      Column {
        Text(
          stringResource(
            StringsR.string.webdav_auto_takeover_message,
            label ?: defaultLabel,
          ),
        )
        if (busy) {
          Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp)) {
            CircularProgressIndicator(modifier = Modifier.padding(end = 8.dp))
            Text(stringResource(StringsR.string.settings_webdav_backup_running))
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onConfirm, enabled = !busy) {
        Text(stringResource(StringsR.string.webdav_auto_takeover_confirm))
      }
    },
    dismissButton = if (busy) {
      ({})
    } else {
      (
        {
          TextButton(onClick = onDismiss) { Text(stringResource(StringsR.string.common_action_cancel)) }
        }
        )
    },
  )
}

@Composable
private fun ScopeHeader(
  allBooks: Boolean,
  selectedCount: Int,
  totalCount: Int,
  onAllBooksChange: (Boolean) -> Unit,
  onSelectAll: () -> Unit,
  onClear: () -> Unit,
) {
  Column {
    Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      modifier = Modifier.fillMaxWidth(),
    ) {
      Text(
        stringResource(StringsR.string.webdav_restore_books_title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.weight(1f),
      )
      Text(
        stringResource(StringsR.string.webdav_restore_selected_count, selectedCount, totalCount),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
      )
    }
    Text(
      stringResource(StringsR.string.webdav_restore_books_summary),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
    )
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
      CheckRow(
        checked = allBooks,
        title = stringResource(StringsR.string.webdav_scope_all_books),
        onCheckedChange = onAllBooksChange,
        modifier = Modifier.weight(1f),
      )
      if (!allBooks) {
        TextButton(onClick = onSelectAll) { Text(stringResource(StringsR.string.webdav_scope_select_all)) }
      }
      TextButton(onClick = onClear, enabled = selectedCount > 0) {
        Text(stringResource(StringsR.string.webdav_scope_clear))
      }
    }
  }
}

@Composable
private fun CheckRow(
  checked: Boolean,
  title: String,
  onCheckedChange: (Boolean) -> Unit,
  modifier: Modifier = Modifier,
  subtitle: String? = null,
  origin: String? = null,
) {
  Row(
    modifier = modifier
      .fillMaxWidth()
      .heightIn(min = 56.dp)
      .clip(MaterialTheme.shapes.small)
      .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
      .padding(horizontal = 4.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Checkbox(checked = checked, onCheckedChange = null)
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Text(
        title,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      if (!subtitle.isNullOrBlank()) {
        Text(
          subtitle,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (!origin.isNullOrBlank()) {
        Text(
          origin,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

/** The folder a book lives in, so a list of book names stays identifiable. */
@Composable
private fun BackupBookOrigin.originLabel(): String? = when (this) {
  is BackupBookOrigin.WebDav -> folderUrl?.let {
    stringResource(StringsR.string.webdav_backup_origin_webdav, it)
  }
  is BackupBookOrigin.Cloud -> entryName?.let {
    stringResource(StringsR.string.webdav_backup_origin_cloud, providerName ?: providerId, it)
  } ?: stringResource(StringsR.string.webdav_backup_origin_cloud_unknown, providerName ?: providerId)
  else -> null
}

@Composable
private fun NoFolderDialog(
  onPickFolder: () -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(StringsR.string.webdav_no_folder_title)) },
    text = { Text(stringResource(StringsR.string.webdav_no_folder_message)) },
    confirmButton = { TextButton(onClick = onPickFolder) { Text(stringResource(StringsR.string.webdav_no_folder_action)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(StringsR.string.common_action_cancel)) } },
  )
}

@Composable
internal fun webDavBackupMessage(state: WebDavBackupUiState): String? = when (state) {
  WebDavBackupUiState.Idle -> null
  WebDavBackupUiState.Busy -> stringResource(StringsR.string.settings_webdav_backup_running)
  is WebDavBackupUiState.BackupDone -> {
    val base = stringResource(StringsR.string.settings_webdav_backup_done, state.books, state.server)
    if (state.settings > 0) {
      "$base · ${stringResource(StringsR.string.webdav_backup_settings_count, state.settings)}"
    } else {
      base
    }
  }
  is WebDavBackupUiState.RestoreDone -> {
    val base = stringResource(StringsR.string.settings_webdav_restore_done, state.restored, state.total, state.server)
    val details = buildList {
      if (state.settings > 0) add(stringResource(StringsR.string.webdav_restore_settings_count, state.settings))
      if (state.prepared > 0) add(stringResource(StringsR.string.webdav_restore_prepared, state.prepared))
      if (state.warnings > 0) add(stringResource(StringsR.string.webdav_restore_warnings, state.warnings))
    }
    listOf(base, *details.toTypedArray()).joinToString(" · ")
  }
  WebDavBackupUiState.NoServer -> stringResource(StringsR.string.settings_webdav_backup_no_server)
  WebDavBackupUiState.NoFolder -> stringResource(StringsR.string.settings_webdav_backup_no_folder)
  WebDavBackupUiState.EmptyShelf -> stringResource(StringsR.string.settings_webdav_backup_empty_shelf)
  is WebDavBackupUiState.BooksLoading -> stringResource(StringsR.string.settings_webdav_backup_books_loading, state.count)
  WebDavBackupUiState.NoBackupFile -> stringResource(StringsR.string.settings_webdav_restore_no_file)
  WebDavBackupUiState.Protected -> stringResource(StringsR.string.webdav_backup_protected)
  WebDavBackupUiState.TargetChanged -> stringResource(StringsR.string.webdav_backup_target_changed)
  is WebDavBackupUiState.Failed -> stringResource(
    StringsR.string.settings_webdav_backup_failed,
    when (state.httpStatus) {
      // A few WebDAV fronts serve the server root read-only while every real
      // folder below it accepts writes; a raw "Http 405" would not say that.
      403, 405 -> stringResource(StringsR.string.webdav_backup_folder_not_writable)
      else -> state.cause?.let { failureCauseMessage(it) }
        ?: state.reason?.takeIf { it.isNotBlank() }
        ?: stringResource(StringsR.string.common_error_generic_message)
    },
  )
}

@Composable
private fun failureCauseMessage(cause: WebDavFailureCause): String = when (cause) {
  WebDavFailureCause.BooksUnavailable -> stringResource(StringsR.string.webdav_error_books_unavailable)
  WebDavFailureCause.TooLarge -> stringResource(StringsR.string.webdav_error_backup_too_large)
  WebDavFailureCause.InvalidFileName -> stringResource(StringsR.string.webdav_error_invalid_file_name)
  WebDavFailureCause.DestinationChanged -> stringResource(StringsR.string.webdav_error_destination_changed)
  WebDavFailureCause.NoCompatibleContent -> stringResource(StringsR.string.webdav_error_no_compatible_content)
  WebDavFailureCause.Authentication -> stringResource(StringsR.string.webdav_error_auth)
  WebDavFailureCause.AccessDenied -> stringResource(StringsR.string.webdav_error_forbidden)
}

@Composable
private fun autoSummary(viewState: WebDavBackupViewState): String {
  val settings = viewState.autoSettings
  if (!settings.enabled) return stringResource(StringsR.string.webdav_auto_disabled)
  val outcome = viewState.autoState.lastOutcome
  val stateText = when (outcome) {
    WebDavAutoBackupOutcome.Uploaded -> stringResource(StringsR.string.webdav_auto_last_uploaded)
    WebDavAutoBackupOutcome.Unchanged -> stringResource(StringsR.string.webdav_auto_last_unchanged)
    WebDavAutoBackupOutcome.Protected -> stringResource(StringsR.string.webdav_auto_last_protected)
    WebDavAutoBackupOutcome.BooksLoading -> stringResource(StringsR.string.webdav_auto_last_loading)
    WebDavAutoBackupOutcome.EmptyShelf, WebDavAutoBackupOutcome.NothingSelected -> stringResource(StringsR.string.webdav_auto_last_empty)
    WebDavAutoBackupOutcome.NoServer, WebDavAutoBackupOutcome.NoFolder, WebDavAutoBackupOutcome.Failed -> stringResource(
      StringsR.string.webdav_auto_last_failed,
    )
    null -> stringResource(StringsR.string.webdav_auto_ready)
  }
  return stateText
}
