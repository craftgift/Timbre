package voice.features.bookOverview.collections.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue.Expanded
import androidx.compose.material3.SheetValue.Hidden
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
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
import voice.features.bookOverview.collections.model.booksToAdd
import voice.features.bookOverview.collections.model.folderId
import voice.features.bookOverview.collections.model.retainShelfBookSelection
import voice.features.bookOverview.collections.model.toggleShelfBookSelection
import voice.features.bookOverview.collections.model.uniqueShelfBooks
import voice.features.bookOverview.overview.BookOverviewItemViewState

@Composable
internal fun ShelfAddBooksDialog(
  ui: ShelfCollectionsUi,
  folder: ShelfCollection,
  books: Collection<Map<BookId, State<BookOverviewItemViewState>>>,
  booksLoaded: Boolean,
  pendingBookIds: Set<BookId> = emptySet(),
) {
  val allBooks = remember(books) { uniqueShelfBooks(books) }
  val candidates = remember(allBooks, ui.state, folder.id, pendingBookIds) {
    // A book that is still being imported is not stored yet: filing it now
    // would leave a membership for a book that may never exist, and would put
    // the book into this folder whenever it is imported later.
    ui.state.booksToAdd(listOf(allBooks), folder.id) - pendingBookIds
  }
  val candidateIds = remember(candidates) { candidates.keys.toSet() }
  var query by rememberSaveable(folder.id) { mutableStateOf("") }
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

  val trimmedQuery = query.trim()
  val shown = remember(candidates, trimmedQuery) {
    candidates.filter { (_, book) ->
      val item = book.value
      trimmedQuery.isEmpty() || item.name.contains(trimmedQuery, ignoreCase = true) ||
        item.author?.contains(trimmedQuery, ignoreCase = true) == true
    }.toList()
  }
  val shownIds = shown.map { it.first }
  val allShownSelected = shownIds.isNotEmpty() && validSelection.containsAll(shownIds)
  val sheetState = rememberBottomSheetState(initialValue = Hidden, enabledValues = setOf(Hidden, Expanded))
  val windowHeight = with(LocalDensity.current) {
    LocalWindowInfo.current.containerSize.height.toDp()
  }
  val panelMaxHeight = (windowHeight * 0.9f).coerceAtLeast(320.dp)

  ModalBottomSheet(onDismissRequest = ui::dismiss, sheetState = sheetState, sheetGesturesEnabled = !ui.busy) {
    Column(
      modifier = Modifier.fillMaxWidth().heightIn(max = panelMaxHeight).padding(horizontal = 20.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            stringResource(R.string.shelf_dialog_add_title),
            style = MaterialTheme.typography.titleLarge,
          )
          Text(
            folder.name,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }
        IconButton(onClick = ui::dismiss, enabled = !ui.busy) {
          Icon(VoiceIcons.Close, contentDescription = stringResource(R.string.shelf_collection_cancel))
        }
      }

      OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.shelf_dialog_search_books)) },
        singleLine = true,
        enabled = !ui.busy,
        leadingIcon = { Icon(VoiceIcons.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
          {
            IconButton(onClick = { query = "" }, enabled = !ui.busy) {
              Icon(VoiceIcons.Close, contentDescription = stringResource(R.string.shelf_dialog_clear_search))
            }
          }
        } else {
          null
        },
      )

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          pluralStringResource(R.plurals.shelf_dialog_selected_count, validSelection.size, validSelection.size),
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(
          enabled = shownIds.isNotEmpty() && !ui.busy,
          onClick = {
            selectedIds = toggleShelfBookSelection(validSelection, shownIds).map(BookId::value)
          },
        ) {
          Text(
            stringResource(if (allShownSelected) R.string.shelf_dialog_clear_selection else R.string.shelf_dialog_select_all),
          )
        }
      }

      if (shown.isEmpty()) {
        Box(
          modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 24.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            stringResource(
              when {
                candidates.isEmpty() -> R.string.shelf_dialog_empty_add
                else -> R.string.shelf_dialog_empty_search
              },
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      } else {
        LazyColumn(
          modifier = Modifier.fillMaxWidth().weight(1f),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          items(shown, key = { it.first.value }) { (id, bookState) ->
            val book = bookState.value
            val checked = id in validSelection
            val sourceFolder = ui.state.folderId(id)?.let { sourceId ->
              ui.state.collections.firstOrNull { it.id == sourceId }?.name
            } ?: stringResource(R.string.shelf_dialog_main_shelf)
            val details = listOfNotNull(book.author?.takeIf(String::isNotBlank), sourceFolder).joinToString(" · ")
            ShelfSelectionRow(
              title = book.name,
              subtitle = details,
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
      Button(
        modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp),
        enabled = validSelection.isNotEmpty() && !ui.busy,
        onClick = { ui.moveBooks(validSelection, folder.id) },
      ) {
        if (ui.busy) {
          CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          Spacer(Modifier.width(10.dp))
          Text(stringResource(R.string.shelf_dialog_moving))
        } else {
          Text(
            pluralStringResource(
              R.plurals.shelf_dialog_add_selected,
              validSelection.size,
              validSelection.size,
            ),
          )
        }
      }
    }
  }
}
