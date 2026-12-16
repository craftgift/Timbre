package voice.features.podcast

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue.Expanded
import androidx.compose.material3.SheetValue.Hidden
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import voice.core.podcast.PodcastFeed
import voice.core.podcast.PodcastFolder
import voice.core.ui.icons.VoiceIcons
import voice.core.strings.R as StringsR

/**
 * A bottom sheet that lists the folders and returns the picked one.
 *
 * A sheet instead of an alert dialog: the list can be long, a sheet keeps the
 * rows reachable with one thumb and shows the current choice as a real row
 * rather than a bare menu of text.
 *
 * [selectedId] marks the current folder; null means "uncategorised", which is
 * always offered first so a feed can be taken out of every folder.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PodcastFolderSheet(
  title: String,
  folders: List<PodcastFolder>,
  selectedId: String?,
  countFor: (PodcastFolder) -> Int,
  onDismiss: () -> Unit,
  onPick: (String?) -> Unit,
) {
  val sheetState = rememberBottomSheetState(initialValue = Hidden, enabledValues = setOf(Hidden, Expanded))
  ModalBottomSheet(
    onDismissRequest = onDismiss,
    sheetState = sheetState,
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .navigationBarsPadding()
        .padding(horizontal = 20.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleLarge,
      )
      PodcastFolderList(
        folders = folders,
        selectedId = selectedId,
        countFor = countFor,
        onPick = onPick,
      )
      TextButton(
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
        onClick = onDismiss,
      ) {
        Text(stringResource(StringsR.string.common_action_cancel))
      }
    }
  }
}

/**
 * The folder rows shared by the move sheet and the import sheet's folder page.
 * Keeping them in one list lets the import sheet swap pages in place instead of
 * closing and reopening a second sheet on every pick.
 */
@Composable
internal fun PodcastFolderList(
  folders: List<PodcastFolder>,
  selectedId: String?,
  countFor: (PodcastFolder) -> Int,
  onPick: (String?) -> Unit,
) {
  LazyColumn(
    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    item(key = "uncategorised") {
      PodcastFolderRow(
        title = stringResource(StringsR.string.podcast_folder_uncategorised),
        subtitle = stringResource(StringsR.string.podcast_folder_move_to_none),
        icon = VoiceIcons.Close,
        selected = selectedId == null,
        onClick = { onPick(null) },
      )
    }
    items(folders, key = { it.id }) { folder ->
      PodcastFolderRow(
        title = folder.name,
        subtitle = stringResource(StringsR.string.podcast_folder_count, countFor(folder)),
        icon = VoiceIcons.Folder,
        selected = selectedId == folder.id,
        onClick = { onPick(folder.id) },
      )
    }
  }
}

/**
 * One folder row: a tinted tile that turns into the accent colour when picked,
 * so the current folder is readable without reading every label.
 */
@Composable
private fun PodcastFolderRow(
  title: String,
  subtitle: String,
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  selected: Boolean,
  onClick: () -> Unit,
) {
  val colors = MaterialTheme.colorScheme
  val shape = RoundedCornerShape(18.dp)
  // A selected row keeps the surface background and only tints it: filling it
  // with primaryContainer turned the light-on-dark palette into light-on-light,
  // and the label became hard to read in the dark theme.
  val container = if (selected) {
    colors.primary.copy(alpha = 0.14f)
  } else {
    colors.surfaceContainerLow
  }
  val outline = if (selected) colors.primary else colors.outlineVariant.copy(alpha = 0.7f)
  val titleColor = if (selected) colors.primary else colors.onSurface
  val subtitleColor = colors.onSurfaceVariant
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .clip(shape)
      .background(container)
      .border(1.dp, outline, shape)
      .clickable(onClick = onClick)
      .padding(horizontal = 14.dp, vertical = 12.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Box(
      modifier = Modifier
        .size(36.dp)
        .clip(CircleShape)
        .background(if (selected) colors.primary.copy(alpha = 0.18f) else colors.surfaceContainerHigh),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        modifier = Modifier.size(18.dp),
        tint = if (selected) colors.primary else colors.onSurfaceVariant,
      )
    }
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(
        text = title,
        style = MaterialTheme.typography.bodyLarge,
        color = titleColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodySmall,
        color = subtitleColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
    if (selected) {
      Icon(
        imageVector = VoiceIcons.Check,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = colors.primary,
      )
    }
  }
}

/**
 * A tappable field that shows the folder an import will be filed under and
 * opens the folder sheet. Styled as a filled row so it reads as a choice, not
 * as a text input next to the url field.
 */
@Composable
internal fun PodcastFolderField(
  label: String,
  folderName: String,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  val colors = MaterialTheme.colorScheme
  val shape = RoundedCornerShape(14.dp)
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelMedium,
      color = colors.onSurfaceVariant,
    )
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .clip(shape)
        .background(colors.surfaceContainerLow)
        .border(1.dp, colors.outlineVariant.copy(alpha = 0.7f), shape)
        .clickable(enabled = enabled, onClick = onClick)
        .padding(horizontal = 14.dp, vertical = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Icon(
        imageVector = VoiceIcons.Folder,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = colors.onSurfaceVariant,
      )
      Text(
        text = folderName,
        modifier = Modifier.weight(1f),
        style = MaterialTheme.typography.bodyLarge,
        color = colors.onSurface,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Icon(
        imageVector = VoiceIcons.ExpandMore,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
        tint = colors.onSurfaceVariant,
      )
    }
  }
}

/**
 * The import dialog as a sheet: a url field, the target folder row and one
 * primary action. An alert dialog forced the buttons into a bottom row and the
 * folder choice into a menu, which read as a form rather than a flow.
 *
 * Picking a folder swaps the sheet content to [PodcastFolderList] in place,
 * so the sheet itself stays open: closing the import sheet and opening a second
 * folder sheet for every pick made the dialog flash and lose its animation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PodcastImportUrlSheet(
  url: String,
  error: String?,
  importing: Boolean,
  folderName: String,
  pickingFolder: Boolean,
  folders: List<PodcastFolder>,
  selectedFolderId: String?,
  countFor: (PodcastFolder) -> Int,
  onUrlChange: (String) -> Unit,
  onDismiss: () -> Unit,
  onOpenFolderPicker: () -> Unit,
  onDismissFolderPicker: () -> Unit,
  onPickFolder: (String?) -> Unit,
  onConfirm: () -> Unit,
) {
  val sheetState = rememberBottomSheetState(initialValue = Hidden, enabledValues = setOf(Hidden, Expanded))
  ModalBottomSheet(
    onDismissRequest = if (pickingFolder) onDismissFolderPicker else onDismiss,
    sheetState = sheetState,
  ) {
    if (pickingFolder) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .navigationBarsPadding()
          .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Text(
          text = stringResource(StringsR.string.podcast_folder_import_target),
          style = MaterialTheme.typography.titleLarge,
        )
        PodcastFolderList(
          folders = folders,
          selectedId = selectedFolderId,
          countFor = countFor,
          onPick = onPickFolder,
        )
        TextButton(
          modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
          onClick = onDismissFolderPicker,
        ) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      }
    } else {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .navigationBarsPadding()
          .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Text(
          text = stringResource(StringsR.string.podcast_import_url),
          style = MaterialTheme.typography.titleLarge,
        )
        androidx.compose.material3.OutlinedTextField(
          value = url,
          onValueChange = onUrlChange,
          modifier = Modifier.fillMaxWidth(),
          singleLine = true,
          enabled = !importing,
          label = { Text(stringResource(StringsR.string.podcast_import_url_hint)) },
          isError = error != null,
          supportingText = error?.let { message -> { Text(message) } },
        )
        PodcastFolderField(
          label = stringResource(StringsR.string.podcast_folder_import_target),
          folderName = folderName,
          enabled = !importing,
          onClick = onOpenFolderPicker,
        )
        if (importing) {
          androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Button(
          modifier = Modifier.fillMaxWidth(),
          enabled = url.isNotBlank() && !importing,
          onClick = onConfirm,
        ) {
          Text(stringResource(StringsR.string.podcast_import_action))
        }
        TextButton(
          modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
          enabled = !importing,
          onClick = onDismiss,
        ) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      }
    }
  }
}
