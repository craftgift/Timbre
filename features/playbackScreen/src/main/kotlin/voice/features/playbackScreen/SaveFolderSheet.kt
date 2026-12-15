package voice.features.playbackScreen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue.Expanded
import androidx.compose.material3.SheetValue.Hidden
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import voice.core.ui.icons.VoiceIcons
import voice.core.webdav.DavSaveException
import voice.core.webdav.DavSaveFolder
import voice.core.webdav.DavSaveService
import voice.features.playbackScreen.view.CloseIcon
import voice.core.strings.R as StringsR

@Composable
internal fun SaveFolderSheet(
  current: String?,
  dav: DavSaveService,
  onLocal: () -> Unit,
  onDav: (DavSaveFolder) -> Unit,
  onDismiss: () -> Unit,
) {
  val latestOnDav by rememberUpdatedState(onDav)
  var path by remember { mutableStateOf(emptyList<DavSaveFolder>()) }
  var refresh by remember { mutableIntStateOf(0) }
  ModalBottomSheet(
    sheetState = rememberBottomSheetState(initialValue = Hidden, enabledValues = setOf(Hidden, Expanded)),
    onDismissRequest = onDismiss,
  ) {
    val folder = path.lastOrNull()
    key(folder, refresh) {
      var entries by remember { mutableStateOf<List<DavSaveFolder>?>(null) }
      var error by remember { mutableStateOf<Int?>(null) }
      var checking by remember { mutableStateOf(false) }
      LaunchedEffect(dav, checking) {
        val selected = folder?.takeIf { checking }
        try {
          if (selected == null) {
            entries = if (folder == null) dav.servers() else dav.children(folder)
          } else {
            dav.check(selected)
          }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          error = folderError(e)
          return@LaunchedEffect
        }
        ensureActive()
        if (selected != null) latestOnDav(selected)
      }
      Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = when {
            folder == null -> stringResource(StringsR.string.save_folder_title)
            path.size > 2 -> "${path.first().label} / … / ${folder.label}"
            else -> path.joinToString(" / ") { it.label }
          },
          style = MaterialTheme.typography.titleLarge,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        CloseIcon(onCloseClick = onDismiss)
      }
      if (folder == null && !current.isNullOrBlank()) {
        Text(
          stringResource(StringsR.string.save_folder_current, current),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.padding(horizontal = 24.dp),
        )
      }
      if (folder != null) {
        TextButton(onClick = { path = path.dropLast(1) }, modifier = Modifier.padding(horizontal = 12.dp)) {
          Icon(VoiceIcons.ChevronLeft, contentDescription = null)
          Text(stringResource(StringsR.string.webdav_browse_up))
        }
      }
      val failure = error
      val rows = entries
      LazyColumn(modifier = Modifier.weight(1f, fill = false).padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (folder == null) {
          item { FolderRow(label = stringResource(StringsR.string.save_folder_local), onClick = onLocal) }
        }
        when {
          failure != null -> item {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
              Text(
                stringResource(failure),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f).padding(vertical = 12.dp),
              )
              TextButton(onClick = { refresh++ }) { Text(stringResource(StringsR.string.common_error_generic_retry)) }
            }
          }
          rows == null || checking -> item {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(12.dp))
          }
          rows.isEmpty() && folder != null -> item {
            Text(
              stringResource(StringsR.string.webdav_backup_folder_empty),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(12.dp),
            )
          }
          else -> items(rows) { entry ->
            FolderRow(entry.label, badge = if (folder == null) stringResource(StringsR.string.folder_add_type_webdav) else null) {
              path = path + entry
            }
          }
        }
      }
      if (folder != null) {
        FilledTonalButton(
          onClick = { checking = true },
          enabled = rows != null && failure == null && !checking,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
          Text(stringResource(StringsR.string.webdav_backup_folder_use))
        }
      }
    }
  }
}

@Composable
private fun FolderRow(
  label: String,
  badge: String? = null,
  onClick: () -> Unit,
) {
  val colors = MaterialTheme.colorScheme
  Row(
    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
      .clickable(onClick = onClick)
      .padding(horizontal = 12.dp, vertical = 9.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Box(
      modifier = Modifier.size(34.dp).background(colors.primaryContainer, RoundedCornerShape(10.dp)),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        if (badge != null) VoiceIcons.Language else VoiceIcons.Folder,
        contentDescription = null,
        tint = colors.onPrimaryContainer,
        modifier = Modifier.size(20.dp),
      )
    }
    Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (badge != null) {
      Text(badge, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
    }
    Icon(VoiceIcons.ChevronRight, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
  }
}

private fun folderError(error: Exception): Int = when ((error as? DavSaveException)?.reason) {
  DavSaveException.Reason.AUTH -> StringsR.string.save_folder_auth
  DavSaveException.Reason.WRITE_DENIED -> StringsR.string.save_action_unwritable
  DavSaveException.Reason.CHANGED -> StringsR.string.save_folder_changed
  DavSaveException.Reason.CONFLICT -> StringsR.string.save_folder_conflict
  DavSaveException.Reason.UNSUPPORTED -> StringsR.string.save_folder_unsupported
  DavSaveException.Reason.MISSING -> StringsR.string.save_folder_missing
  DavSaveException.Reason.NETWORK, null -> StringsR.string.save_folder_network
}
