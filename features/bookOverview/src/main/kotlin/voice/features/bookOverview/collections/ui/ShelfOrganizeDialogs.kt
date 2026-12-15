package voice.features.bookOverview.collections.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import voice.core.data.BookId
import voice.core.ui.coverPlaceholder
import voice.core.ui.icons.VoiceIcons
import voice.features.bookOverview.R
import voice.features.bookOverview.collections.model.ShelfCollection
import voice.features.bookOverview.collections.model.ShelfTile
import voice.features.bookOverview.collections.model.bookIdsIn
import voice.features.bookOverview.collections.model.retainShelfBookSelection
import voice.features.bookOverview.collections.model.toggleShelfBookSelection
import voice.features.bookOverview.collections.model.uniqueShelfBooks
import voice.features.bookOverview.overview.BookOverviewItemViewState

/**
 * Folder list of one organizing step. What is offered comes from the purpose:
 * only a move can target the main shelf, a move never offers the folder it
 * moves, and the merge steps only work on the folders that were picked.
 *
 * Cloud directories are listed but never selectable: they hold no shelf books,
 * so offering them would walk the user through steps that end in nothing.
 */
@Composable
internal fun ShelfPickFoldersDialog(
  ui: ShelfCollectionsUi,
  selection: FolderDialog.PickFolders,
  counts: Map<String, Int>,
  mainCount: Int,
  knownBooks: Set<BookId>,
) {
  val folders = ui.state.collections
  val clouds = ui.cloudTiles
  val multi = selection.purpose == FolderPickPurpose.MergeSources
  val shown = when (selection.purpose) {
    FolderPickPurpose.MergeTarget -> folders.filter { it.id in selection.sources }
    FolderPickPurpose.MoveTarget -> folders.filterNot { it.id in selection.sources }
    else -> folders
  }
  AlertDialog(
    onDismissRequest = ui::dismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    title = { Text(stringResource(selection.purpose.title())) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(selection.purpose.hint()))
        LazyColumn(Modifier.heightIn(max = 320.dp)) {
          if (selection.purpose == FolderPickPurpose.MoveTarget) {
            item(key = "main") {
              ShelfFolderRow(
                title = stringResource(R.string.shelf_collection_main),
                subtitle = bookCountText(mainCount),
                icon = VoiceIcons.CollectionsBookmark,
                showCheck = false,
                showChevron = true,
                enabled = !ui.busy,
                onClick = { ui.pickFolder(null, knownBooks) },
              )
            }
          }
          items(shown, key = { it.id }) { folder ->
            val count = counts[folder.id] ?: 0
            // An empty source folder is shown with its reason instead of
            // silently swallowing the tap.
            val movable = selection.purpose != FolderPickPurpose.MoveSource || count > 0
            ShelfFolderRow(
              title = folder.name,
              subtitle = if (selection.purpose == FolderPickPurpose.MoveSource && count == 0) {
                stringResource(R.string.shelf_action_empty_folder)
              } else {
                bookCountText(count)
              },
              checked = folder.id in selection.sources,
              showCheck = multi,
              showChevron = !multi,
              enabled = !ui.busy && movable,
              onClick = { ui.pickFolder(folder.id, knownBooks) },
            )
          }
          items(clouds, key = { it.key }) { cloud ->
            ShelfFolderRow(
              title = cloudTileTitle(cloud.mapping),
              subtitle = stringResource(R.string.shelf_cloud_unsupported_organize),
              icon = VoiceIcons.CloudDrive,
              showCheck = false,
              showChevron = false,
              enabled = false,
              onClick = {},
            )
          }
        }
        if (ui.failed) {
          FolderError(ui.failure)
        }
      }
    },
    confirmButton = {
      if (multi) {
        TextButton(enabled = ui.canMutate && selection.sources.size >= 2, onClick = ui::openMergeTargets) {
          Text(stringResource(R.string.shelf_dialog_next))
        }
      }
    },
    dismissButton = { FolderCancel(ui) },
  )
}

@Composable
private fun bookCountText(count: Int): String = pluralStringResource(R.plurals.shelf_collection_book_count, count, count)

/** Manual order of the whole shelf row: folders and cloud directories together. Nothing is written until confirmed. */
@Composable
internal fun ShelfReorderDialog(ui: ShelfCollectionsUi) {
  val tiles = ui.tiles
  var order by rememberSaveable { mutableStateOf(emptyList<String>()) }
  val ordered = remember(order, tiles) {
    val byKey = tiles.associateBy { it.key }
    order.mapNotNull(byKey::get) + tiles.filterNot { it.key in order }
  }
  val changed = ordered.map { it.key } != tiles.map { it.key }
  AlertDialog(
    onDismissRequest = ui::dismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    title = { Text(stringResource(R.string.shelf_dialog_reorder_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.shelf_dialog_reorder_hint))
        LazyColumn(Modifier.heightIn(max = 320.dp)) {
          itemsIndexed(ordered, key = { _, tile -> tile.key }) { index, tile ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
              Icon(
                if (tile is ShelfTile.Cloud) VoiceIcons.CloudDrive else VoiceIcons.Folder,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              Text(
                tile.title(),
                modifier = Modifier.weight(1f).padding(start = 10.dp),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
              )
              IconButton(
                enabled = !ui.busy && index > 0,
                onClick = { order = ordered.swappedKeys(index, index - 1) },
              ) {
                Icon(VoiceIcons.ExpandLess, stringResource(R.string.shelf_dialog_move_up))
              }
              IconButton(
                enabled = !ui.busy && index < ordered.lastIndex,
                onClick = { order = ordered.swappedKeys(index, index + 1) },
              ) {
                Icon(VoiceIcons.ExpandMore, stringResource(R.string.shelf_dialog_move_down))
              }
            }
          }
        }
        FolderError(ui.failure)
        if (ui.busy) FolderBusy()
      }
    },
    confirmButton = {
      TextButton(enabled = changed && ui.canMutate, onClick = { ui.reorderTiles(ordered.map { it.key }) }) {
        Text(stringResource(R.string.shelf_collection_save))
      }
    },
    dismissButton = { FolderCancel(ui) },
  )
}

@Composable
private fun ShelfTile.title(): String = when (this) {
  is ShelfTile.Folder -> folder.name
  is ShelfTile.Cloud -> cloudTileTitle(mapping)
}

/** Books of one folder, with the selection that goes back to the main shelf. */
@Composable
internal fun ShelfExportBooksDialog(
  ui: ShelfCollectionsUi,
  folder: ShelfCollection,
  books: Collection<Map<BookId, State<BookOverviewItemViewState>>>,
  booksLoaded: Boolean,
) {
  val allBooks = remember(books) { uniqueShelfBooks(books) }
  val candidates = remember(allBooks, ui.state, folder.id) {
    val members = ui.state.bookIdsIn(folder.id)
    allBooks.filterKeys { it in members }
  }
  val shown = remember(candidates) { candidates.toList() }
  val candidateIds = remember(candidates) { candidates.keys.toSet() }
  var selectedIds by rememberSaveable(folder.id) { mutableStateOf(emptyList<String>()) }
  val selected = remember(selectedIds) { selectedIds.mapTo(linkedSetOf(), ::BookId) }
  val validSelection = retainShelfBookSelection(selected, candidateIds)
  LaunchedEffect(candidateIds, ui.loading, ui.loadFailed, booksLoaded) {
    selectedIds = retainShelfBookSelection(
      selected,
      candidateIds,
      candidatesLoaded = !ui.loading && !ui.loadFailed && booksLoaded,
    ).map(BookId::value)
  }
  val allSelected = candidateIds.isNotEmpty() && validSelection.containsAll(candidateIds)
  AlertDialog(
    onDismissRequest = ui::dismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    title = { Text(stringResource(R.string.shelf_dialog_export_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(folder.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        Text(stringResource(R.string.shelf_dialog_export_hint))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Text(
            pluralStringResource(R.plurals.shelf_dialog_selected_count, validSelection.size, validSelection.size),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
          )
          TextButton(
            enabled = candidateIds.isNotEmpty() && !ui.busy,
            onClick = { selectedIds = toggleShelfBookSelection(validSelection, candidateIds).map(BookId::value) },
          ) {
            Text(
              stringResource(
                if (allSelected) R.string.shelf_dialog_clear_selection else R.string.shelf_dialog_select_all,
              ),
            )
          }
        }
        if (shown.isEmpty()) {
          Text(stringResource(R.string.shelf_dialog_export_empty), style = MaterialTheme.typography.bodyMedium)
        } else {
          LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            items(shown, key = { it.first.value }) { (id, bookState) ->
              val book = bookState.value
              val checked = id in validSelection
              ShelfSelectionRow(
                title = book.name,
                subtitle = book.author?.takeIf(String::isNotBlank),
                checked = checked,
                enabled = !ui.busy,
                onClick = {
                  selectedIds = (if (checked) validSelection - id else validSelection + id).map(BookId::value)
                },
                leading = {
                  AsyncImage(
                    model = book.cover,
                    contentDescription = null,
                    modifier = Modifier.size(48.dp).clip(MaterialTheme.shapes.medium),
                    error = painterResource(coverPlaceholder(id)),
                    contentScale = ContentScale.Crop,
                  )
                },
              )
            }
          }
        }
        if (ui.failed) {
          FolderError(ui.failure)
        }
        if (ui.busy) FolderBusy()
      }
    },
    confirmButton = {
      TextButton(enabled = validSelection.isNotEmpty() && !ui.busy, onClick = { ui.exportBooks(validSelection) }) {
        Text(
          pluralStringResource(R.plurals.shelf_dialog_export_count, validSelection.size, validSelection.size),
        )
      }
    },
    dismissButton = { FolderCancel(ui) },
  )
}

/** Last step of a merge: the other picked folders go away with their covers. */
@Composable
internal fun ShelfConfirmMergeDialog(
  ui: ShelfCollectionsUi,
  selection: FolderDialog.ConfirmMerge,
) {
  val folders = ui.state.collections
  val target = folders.firstOrNull { it.id == selection.targetId }
  val dissolving = folders.filter { it.id in selection.sources && it.id != selection.targetId }
  AlertDialog(
    onDismissRequest = ui::dismiss,
    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    titleContentColor = MaterialTheme.colorScheme.onSurface,
    textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    title = { Text(stringResource(R.string.shelf_dialog_merge_pick_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.shelf_dialog_merge_confirm_message, target?.name.orEmpty()))
        dissolving.forEach { folder ->
          Text(folder.name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        FolderError(ui.failure)
        if (ui.busy) FolderBusy()
      }
    },
    confirmButton = {
      TextButton(enabled = !ui.busy && dissolving.isNotEmpty(), onClick = ui::confirmMerge) {
        Text(stringResource(R.string.shelf_dialog_merge_confirm_action), color = MaterialTheme.colorScheme.error)
      }
    },
    dismissButton = { FolderCancel(ui) },
  )
}

private fun FolderPickPurpose.title(): Int {
  return when (this) {
    FolderPickPurpose.ImportTarget -> R.string.shelf_dialog_import_title
    FolderPickPurpose.ExportSource -> R.string.shelf_dialog_export_pick_title
    FolderPickPurpose.MoveSource -> R.string.shelf_dialog_move_pick_title
    FolderPickPurpose.MoveTarget -> R.string.shelf_dialog_move_target_title
    FolderPickPurpose.MergeSources -> R.string.shelf_dialog_merge_pick_title
    FolderPickPurpose.MergeTarget -> R.string.shelf_dialog_merge_target_title
  }
}

private fun FolderPickPurpose.hint(): Int {
  return when (this) {
    FolderPickPurpose.ImportTarget -> R.string.shelf_dialog_import_hint
    FolderPickPurpose.ExportSource -> R.string.shelf_dialog_export_pick_hint
    FolderPickPurpose.MoveSource -> R.string.shelf_dialog_move_pick_hint
    FolderPickPurpose.MoveTarget -> R.string.shelf_dialog_move_target_hint
    FolderPickPurpose.MergeSources -> R.string.shelf_dialog_merge_pick_hint
    FolderPickPurpose.MergeTarget -> R.string.shelf_dialog_merge_target_hint
  }
}

private fun List<ShelfTile>.swappedKeys(
  from: Int,
  to: Int,
): List<String> {
  val keys = mapTo(mutableListOf()) { it.key }
  val moved = keys.removeAt(from)
  keys.add(to, moved)
  return keys
}
