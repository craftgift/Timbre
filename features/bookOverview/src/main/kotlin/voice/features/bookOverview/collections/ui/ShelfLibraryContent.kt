package voice.features.bookOverview.collections.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.imageLoader
import voice.core.data.BookId
import voice.core.ui.coverPlaceholder
import voice.core.ui.icons.VoiceIcons
import voice.features.bookOverview.R
import voice.features.bookOverview.collections.model.ShelfCollectionsState
import voice.features.bookOverview.collections.model.bookCounts
import voice.features.bookOverview.collections.model.booksInFolder
import voice.features.bookOverview.collections.model.filledSection
import voice.features.bookOverview.collections.model.uniqueShelfBooks
import voice.features.bookOverview.overview.BookOverviewCategory
import voice.features.bookOverview.overview.BookOverviewItemViewState
import voice.features.bookOverview.overview.BookOverviewLayoutMode
import voice.features.bookOverview.overview.BookOverviewViewState
import voice.features.bookOverview.views.EmptyShelf
import voice.features.bookOverview.views.GridBooks
import voice.features.bookOverview.views.ListBooks
import voice.features.bookOverview.views.ShelfCoverPrefetcher
import voice.features.bookOverview.views.shelfCoverPrefetchRequests
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
internal fun ShelfLibraryContent(
  viewState: BookOverviewViewState,
  collections: ShelfCollectionsUi?,
  onBookClick: (BookId) -> Unit,
  onBookLongClick: (BookId) -> Unit,
  onRetryImport: (BookId) -> Unit,
  onPermissionBugCardClick: () -> Unit,
) {
  val state = collections?.state
  val folder = collections?.activeFolder
  val columns = if (viewState.layoutMode == BookOverviewLayoutMode.Grid) gridColumns() else 1
  // One or two tiles in "currently playing" leave the top of the shelf blank.
  // The main shelf only holds unfiled books, so those are the ones promoted
  // into the section until it covers a screen; unstarted books are the last
  // thing to borrow. Inside a folder the shelf stays honest to its membership.
  val sectionFillTarget = columns * when (viewState.layoutMode) {
    BookOverviewLayoutMode.Grid -> GRID_FILL_ROWS
    BookOverviewLayoutMode.List -> LIST_FILL_ROWS
  }
  val books = remember(viewState.books, state, folder?.id, sectionFillTarget) {
    val projected = state?.booksInFolder(viewState.books, folder?.id) ?: viewState.books
    if (folder != null) {
      projected
    } else {
      projected.filledSection(
        target = BookOverviewCategory.CURRENT,
        donors = listOf(BookOverviewCategory.NOT_STARTED),
        minimumSize = sectionFillTarget,
      ).toSortedMap()
    }
  }
  val visibleBooks = books.values.flatMap { categoryBooks -> categoryBooks.values.map { it.value } }
  val coverSizePx = with(LocalDensity.current) {
    when (viewState.layoutMode) {
      BookOverviewLayoutMode.Grid -> 180.dp.roundToPx()
      BookOverviewLayoutMode.List -> 76.dp.roundToPx()
    }
  }
  val coverPrefetchRequests = remember(visibleBooks, viewState.layoutMode, columns, coverSizePx) {
    shelfCoverPrefetchRequests(visibleBooks, viewState.layoutMode, columns, coverSizePx)
  }
  val context = LocalContext.current
  val coverPrefetcher = remember(context) { ShelfCoverPrefetcher(context, context.imageLoader) }
  LaunchedEffect(coverPrefetcher, coverPrefetchRequests) {
    coverPrefetcher.prefetch(coverPrefetchRequests)
  }
  val counts = remember(viewState.books, state) { state?.bookCounts(viewState.books.values).orEmpty() }
  val totalCount = remember(viewState.books) { uniqueShelfBooks(viewState.books.values).size }
  val mainCount = remember(totalCount, counts) { (totalCount - counts.values.sum()).coerceAtLeast(0) }
  val visibleCount = books.values.sumOf { it.size }
  val snackbar = remember { SnackbarHostState() }
  val message = collections?.message
  val messageVersion = collections?.messageVersion
  val messageText = when (message) {
    ShelfCollectionMessage.Saved -> stringResource(R.string.shelf_collection_saved)
    is ShelfCollectionMessage.Imported -> message.folderName?.let { folderName ->
      pluralStringResource(
        R.plurals.shelf_collection_imported_count,
        message.bookCount,
        message.bookCount,
        folderName,
      )
    } ?: stringResource(R.string.shelf_collection_imported_shelf)
    is ShelfCollectionMessage.Removed -> when {
      message.failed > 0 || !message.coversCleared -> stringResource(
        if (message.coversCleared) R.string.shelf_removal_report else R.string.shelf_removal_cover_error,
        message.folders + message.clouds,
        message.failed,
      )
      message.clouds == 0 -> pluralStringResource(
        R.plurals.shelf_collection_deleted_count,
        message.folders,
        message.folders,
      )
      message.folders == 0 -> pluralStringResource(
        R.plurals.shelf_cloud_deleted_count,
        message.clouds,
        message.clouds,
      )
      else -> stringResource(R.string.shelf_collection_deleted_mixed, message.folders, message.clouds)
    }
    is ShelfCollectionMessage.Moved -> pluralStringResource(
      R.plurals.shelf_collection_moved,
      message.count,
      message.count,
      message.destination ?: stringResource(R.string.shelf_collection_main),
    )
    ShelfCollectionMessage.NotReady -> stringResource(R.string.shelf_collection_not_ready)
    is ShelfCollectionMessage.Merged -> pluralStringResource(
      R.plurals.shelf_collection_merged,
      message.count,
      message.count,
    )
    ShelfCollectionMessage.CloudUnsupported -> stringResource(R.string.shelf_cloud_unsupported_drop)
    null -> null
  }
  LaunchedEffect(messageVersion) {
    if (messageText != null && messageVersion != null) {
      // Consume first: a second folder edit while the toast is on screen must
      // replace it instead of waiting for the previous one to time out.
      collections.consumeMessage(messageVersion)
      snackbar.showSnackbar(messageText)
    }
  }
  val scrollStates = rememberSaveableStateHolder()
  val returnThreshold = with(LocalDensity.current) { 80.dp.toPx() }
  // Follows the finger while a folder is dragged to the right, so the return
  // gesture is visible before it is released instead of jumping on the up event.
  var swipeOffset by remember { mutableFloatStateOf(0f) }
  LaunchedEffect(folder?.id) { swipeOffset = 0f }
  var contentOrigin by remember { mutableStateOf(Offset.Zero) }
  Box(Modifier.fillMaxSize().onGloballyPositioned { contentOrigin = it.positionInRoot() }) {
    Column(Modifier.fillMaxSize()) {
      if (collections != null) {
        // The same row on the main shelf and inside a folder: opening a folder
        // only moves the highlight, so nothing jumps or resizes. Mapped cloud
        // directories sit in this row next to the folders, in one order.
        ShelfFolderBar(
          ui = collections,
          counts = counts,
          mainCount = mainCount,
          compact = viewState.layoutMode == BookOverviewLayoutMode.List,
        )
        // Folders are an extra layer on top of the books: when they cannot be
        // read the shelf still shows its books, with a line to retry.
        if (collections.loadFailed) ShelfFolderLoadError(collections::reload)
      }
      Box(
        Modifier.weight(1f).fillMaxSize().testTag("shelf-book-content")
          .offset { IntOffset(swipeOffset.roundToInt(), 0) }
          // The return swipe is handled in the initial pass so the shelf pager
          // next to it cannot swallow the horizontal drag that leaves a folder.
          .pointerInput(collections, folder?.id, returnThreshold) {
            if (collections == null || folder == null) return@pointerInput
            awaitEachGesture {
              val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
              if (collections.drag.dragging || collections.dialog != null || collections.busy) return@awaitEachGesture
              var horizontal = false
              try {
                while (true) {
                  val event = awaitPointerEvent(PointerEventPass.Initial)
                  val change = event.changes.firstOrNull { it.id == down.id } ?: break
                  if (change.isConsumed || collections.drag.dragging || collections.dialog != null || collections.busy) break
                  if (!horizontal && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                  val distance = change.position - down.position
                  if (!horizontal) {
                    if (abs(distance.y) >= viewConfiguration.touchSlop && abs(distance.y) >= abs(distance.x)) break
                    horizontal = abs(distance.x) >= viewConfiguration.touchSlop && abs(distance.x) > abs(distance.y)
                  }
                  if (horizontal) {
                    swipeOffset = distance.x.coerceAtLeast(0f)
                    change.consume()
                  }
                  if (change.changedToUpIgnoreConsumed()) {
                    if (horizontal && distance.x >= returnThreshold) collections.close()
                    break
                  }
                }
              } finally {
                swipeOffset = 0f
              }
            }
          },
      ) {
        when {
          // A slow or broken folder store never hides the library: the books
          // come from their own stores and are shown while the folders load.
          // An empty library is only claimed once the stores delivered their
          // first value, otherwise a cold start flashes "no books" before the
          // shelf arrives.
          visibleCount == 0 && viewState.booksLoaded &&
            !(viewState.showStoragePermissionBugCard && folder == null) && !viewState.searchActive -> {
            if (collections != null && folder != null) {
              ShelfFolderEmpty(onAdd = { collections.addBooks(folder) })
            } else if (collections != null && totalCount > 0) {
              ShelfOrganizedEmpty()
            } else if (viewState.cloudMappings.isEmpty()) {
              if (state?.collections.isNullOrEmpty()) {
                EmptyShelf()
              }
            } else {
              // Only cloud directories are on the row: the shelf says where
              // they went instead of leaving a blank page under the tiles.
              ShelfCloudOnlyHint()
            }
          }
          else -> scrollStates.SaveableStateProvider("${folder?.id ?: "main"}-${viewState.layoutMode}") {
            when (viewState.layoutMode) {
              BookOverviewLayoutMode.List -> ListBooks(
                books = books,
                onBookClick = onBookClick,
                onBookLongClick = onBookLongClick,
                onRetryImport = onRetryImport,
                showPermissionBugCard = viewState.showStoragePermissionBugCard && folder == null,
                onPermissionBugCardClick = onPermissionBugCardClick,
                modifier = Modifier.fillMaxSize(),
                drag = collections?.drag,
              )
              BookOverviewLayoutMode.Grid -> GridBooks(
                books = books,
                onBookClick = onBookClick,
                onBookLongClick = onBookLongClick,
                onRetryImport = onRetryImport,
                showPermissionBugCard = viewState.showStoragePermissionBugCard && folder == null,
                onPermissionBugCardClick = onPermissionBugCardClick,
                modifier = Modifier.fillMaxSize(),
                drag = collections?.drag,
              )
            }
          }
        }
      }
    }
    val dragging = collections?.drag?.dragging == true
    if (collections != null && dragging) {
      ShelfDragHint(
        ui = collections,
        state = state,
        modifier = Modifier.align(Alignment.BottomCenter).padding(horizontal = 24.dp, vertical = 72.dp),
      )
      ShelfDragGhost(ui = collections, viewState = viewState, origin = contentOrigin)
    }
    // A snackbar from the previous action can still be on screen when the next
    // drag starts; move it above the hint instead of letting the two overlap.
    SnackbarHost(
      snackbar,
      Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = if (dragging) 150.dp else 72.dp),
    ) { data ->
      Snackbar(
        modifier = Modifier.border(
          width = 1.dp,
          color = MaterialTheme.colorScheme.outlineVariant,
          shape = MaterialTheme.shapes.large,
        ),
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
      ) {
        Text(data.visuals.message)
      }
    }
  }
}

/**
 * The drag hint names the folder under the finger, so a drop is not a guess.
 * The hover state is read here and not in the shelf, so moving across a folder
 * tile recomposes this line instead of the whole shelf with its book list.
 */
private fun draggedBookOf(
  ui: ShelfCollectionsUi,
  viewState: BookOverviewViewState,
): BookOverviewItemViewState? {
  val id = ui.drag.draggingBook ?: return null
  return viewState.books.values.firstNotNullOfOrNull { category -> category[id]?.value }
}

@Composable
private fun ShelfDragHint(
  ui: ShelfCollectionsUi,
  state: ShelfCollectionsState?,
  modifier: Modifier = Modifier,
) {
  val drag = ui.drag
  val text = if (drag.hoveredUnsupported) {
    // A cloud directory cannot take shelf books: the hint says so while the
    // finger is still on it, so the refusal never arrives as a surprise.
    stringResource(R.string.shelf_cloud_unsupported_drop)
  } else if (drag.hovering) {
    val hoveredId = drag.hoveredFolderId
    val name = if (hoveredId == null) {
      null
    } else {
      state?.collections?.firstOrNull { it.id == hoveredId }?.name
    } ?: stringResource(R.string.shelf_collection_main)
    stringResource(R.string.shelf_collection_drag_hint_target, name)
  } else {
    stringResource(R.string.shelf_collection_drag_hint)
  }
  Surface(
    modifier = modifier,
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surfaceContainerHigh,
    contentColor = MaterialTheme.colorScheme.onSurface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Text(text, Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
  }
}

/**
 * The book that follows the finger while it is dragged to a folder. Only the
 * cover travels: a title next to the finger hides the folder it is dropped on.
 * It is laid out from the drag position alone, so moving it never recomposes
 * the shelf.
 */
@Composable
private fun ShelfDragGhost(
  ui: ShelfCollectionsUi,
  viewState: BookOverviewViewState,
  origin: Offset,
) {
  // Read here, so starting and ending a drag only recomposes the ghost.
  val book = draggedBookOf(ui, viewState) ?: return
  val drag = ui.drag
  var size by remember { mutableStateOf(IntSize.Zero) }
  Surface(
    modifier = Modifier
      .onSizeChanged { size = it }
      // The ghost repeats a book that is already on the shelf, so it stays out of
      // the semantics tree instead of showing up twice for a screen reader.
      .clearAndSetSemantics { }
      .offset {
        val position = drag.position
        if (position == Offset.Unspecified) {
          IntOffset.Zero
        } else {
          IntOffset(
            (position.x - origin.x - size.width / 2f).roundToInt(),
            (position.y - origin.y - size.height / 2f).roundToInt(),
          )
        }
      },
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceContainerHighest,
    shadowElevation = 12.dp,
    tonalElevation = 6.dp,
  ) {
    AsyncImage(
      model = book.cover,
      contentDescription = null,
      modifier = Modifier.size(64.dp).clip(MaterialTheme.shapes.medium),
      error = painterResource(coverPlaceholder(book.id)),
      contentScale = ContentScale.Crop,
    )
  }
}

@Composable
private fun ShelfOrganizedEmpty() {
  Column(
    Modifier.fillMaxSize().padding(28.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(VoiceIcons.Folder, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
    Text(
      stringResource(R.string.shelf_collection_all_filed),
      Modifier.padding(top = 16.dp),
      style = MaterialTheme.typography.titleMedium,
      textAlign = TextAlign.Center,
    )
    Text(
      stringResource(R.string.shelf_collection_organized_hint),
      Modifier.padding(top = 8.dp),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
  }
}

@Composable
private fun ShelfCloudOnlyHint() {
  Column(
    Modifier.fillMaxSize().padding(28.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(VoiceIcons.CloudDrive, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f))
    Text(
      stringResource(R.string.shelf_cloud_only),
      Modifier.padding(top = 16.dp),
      style = MaterialTheme.typography.titleMedium,
      textAlign = TextAlign.Center,
    )
    Text(
      stringResource(R.string.shelf_cloud_only_hint),
      Modifier.padding(top = 8.dp),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
  }
}

@Composable
private fun ShelfFolderEmpty(onAdd: () -> Unit) {
  Column(
    Modifier.fillMaxSize().padding(28.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.Center,
  ) {
    Icon(
      VoiceIcons.Folder,
      null,
      Modifier.size(56.dp),
      tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
    )
    Text(
      stringResource(R.string.shelf_collection_empty),
      Modifier.padding(top = 16.dp),
      style = MaterialTheme.typography.titleMedium,
      textAlign = TextAlign.Center,
    )
    Text(
      stringResource(R.string.shelf_collection_empty_hint),
      Modifier.padding(top = 8.dp, bottom = 20.dp),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      textAlign = TextAlign.Center,
    )
    FilledTonalButton(onClick = onAdd) {
      Icon(VoiceIcons.Add, null, Modifier.size(18.dp))
      Spacer(Modifier.width(6.dp))
      Text(stringResource(R.string.shelf_collection_add_books))
    }
  }
}

@Composable
private fun ShelfFolderLoadError(onRetry: () -> Unit) {
  Row(
    modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 4.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Text(
      stringResource(R.string.shelf_collection_load_error),
      modifier = Modifier.weight(1f),
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.error,
    )
    TextButton(onClick = onRetry) { Text(stringResource(R.string.shelf_collection_retry)) }
  }
}

/** Rows of grid cards a filled "currently playing" section has to cover. */
private const val GRID_FILL_ROWS = 3

/** Rows of list entries a filled "currently playing" section has to cover. */
private const val LIST_FILL_ROWS = 6

/** Columns the shelf grid actually lays out: it uses adaptive 160dp cells. */
@Composable
private fun gridColumns(): Int {
  val widthPx = LocalResources.current.displayMetrics.widthPixels.toFloat()
  val cellPx = with(LocalDensity.current) { 160.dp.toPx() }
  return (widthPx / cellPx).toInt().coerceAtLeast(1)
}
