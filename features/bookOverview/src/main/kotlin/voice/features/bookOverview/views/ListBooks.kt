package voice.features.bookOverview.views

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.toUpperCase
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import voice.core.data.BookId
import voice.core.ui.SeamlessCoverImage
import voice.core.ui.coverPlaceholder
import voice.core.ui.sharedCoverElementModifier
import voice.features.bookOverview.collections.ui.ShelfFolderDragState
import voice.features.bookOverview.overview.BookOverviewCategory
import voice.features.bookOverview.overview.BookOverviewItemViewState

@Composable
internal fun ListBooks(
  books: Map<BookOverviewCategory, Map<BookId, State<BookOverviewItemViewState>>>,
  onBookClick: (BookId) -> Unit,
  onBookLongClick: (BookId) -> Unit,
  onRetryImport: (BookId) -> Unit,
  showPermissionBugCard: Boolean,
  onPermissionBugCardClick: () -> Unit,
  modifier: Modifier = Modifier,
  drag: ShelfFolderDragState? = null,
) {
  LazyColumn(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(8.dp),
    contentPadding = PaddingValues(top = 12.dp, start = 8.dp, end = 8.dp, bottom = 88.dp),
  ) {
    if (showPermissionBugCard) {
      item {
        PermissionBugCard(onPermissionBugCardClick)
      }
    }
    books.forEach { (category, books) ->
      if (books.isEmpty()) return@forEach
      stickyHeader(
        key = category,
        contentType = "header",
      ) {
        Header(
          modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            .padding(vertical = 8.dp, horizontal = 8.dp),
          category = category,
        )
      }
      items(
        items = books.toList(),
        key = { (bookId, _) -> bookId.value },
        contentType = { "item" },
      ) { (_, bookState) ->
        ListBookRow(
          book = bookState.value,
          onBookClick = onBookClick,
          onBookLongClick = onBookLongClick,
          onRetryImport = onRetryImport,
          drag = drag,
        )
      }
    }
    item {
      Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.systemBars))
    }
  }
}

@Composable
internal fun ListBookRow(
  book: BookOverviewItemViewState,
  onBookClick: (BookId) -> Unit,
  onBookLongClick: (BookId) -> Unit,
  onRetryImport: (BookId) -> Unit,
  modifier: Modifier = Modifier,
  drag: ShelfFolderDragState? = null,
) {
  BookCard(
    bookId = book.id,
    onBookClick = onBookClick,
    onBookLongClick = onBookLongClick,
    drag = drag,
    modifier = modifier,
  ) {
    Column(Modifier.padding()) {
      val importProgress = book.importProgress
      if (importProgress != null) {
        BookImportProgressLine(progress = importProgress)
      }
      Row(verticalAlignment = Alignment.CenterVertically) {
        CoverImage(book.id, book.cover)

        Column(
          Modifier
            .padding(start = 12.dp)
            .weight(1f),
        ) {
          if (book.author != null) {
            Text(
              text = book.author.toUpperCase(LocaleList.current),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
            )
          }

          Text(
            text = book.name,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
          )

          val importError = book.importError
          if (importError != null) {
            // a book whose import failed keeps its card, with the reason and a
            // retry instead of silently disappearing
            BookImportErrorRow(
              error = importError,
              onRetry = { onRetryImport(book.id) },
              modifier = Modifier.padding(end = 4.dp),
            )
          } else if (importProgress != null) {
            // the total duration of the book is not known while it is imported
            BookImportProgressText(
              progress = importProgress,
              modifier = Modifier.padding(end = 12.dp),
            )
          } else {
            BookRemainingProgressRow(
              modifier = Modifier
                .padding(end = 12.dp),
              remainingTime = book.remainingTime,
              progress = book.progress,
              remainingTimeMaxLines = 1,
              progressMaxLines = 1,
            )
          }
        }
      }

      if (book.progress > 0.05f) {
        // the bar is inset from the card edges because the card's large corner
        // radius would otherwise clip the ends of a full width bar
        BookProgressIndicator(
          progress = book.progress,
          modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, bottom = 10.dp)
            .height(4.dp)
            .clip(MaterialTheme.shapes.small),
          color = MaterialTheme.colorScheme.primary,
          trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun CoverImage(
  bookId: BookId,
  cover: String?,
) {
  val startPadding = 16.dp
  val endPadding = 16.dp
  // Decode at the on-screen size so a full-resolution cover does not thrash
  // memory while the shelf scrolls.
  val coverSizePx = with(LocalDensity.current) { 76.dp.roundToPx() }
  SeamlessCoverImage(
    modifier = Modifier
      .padding(top = 8.dp, start = 8.dp, bottom = 8.dp)
      .size(76.dp)
      .sharedCoverElementModifier(bookId)
      .clip(RoundedCornerShape(topStart = startPadding, bottomStart = startPadding, topEnd = endPadding, bottomEnd = endPadding)),
    uri = cover,
    sizePx = coverSizePx,
    error = painterResource(id = coverPlaceholder(bookId)),
  )
}

@Composable
@Preview
private fun ListBookRowPreviewWithProgress() {
  ListBookRow(BookOverviewPreviewParameterProvider().book().copy(progress = 0.6f), {}, {}, {})
}

@Composable
@Preview
private fun ListBookRowPreviewWithoutProgress() {
  ListBookRow(BookOverviewPreviewParameterProvider().book().copy(progress = 0f), {}, {}, {})
}
