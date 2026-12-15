package voice.features.bookOverview.views

import android.content.Context
import coil.ImageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import voice.features.bookOverview.overview.BookOverviewItemViewState
import voice.features.bookOverview.overview.BookOverviewLayoutMode

private const val GRID_PREFETCH_ROWS = 2
private const val LIST_PREFETCH_ITEMS = 6

internal data class ShelfCoverRequest(
  val uri: String,
  val sizePx: Int,
)

internal fun shelfCoverPrefetchRequests(
  visibleBooks: List<BookOverviewItemViewState>,
  layoutMode: BookOverviewLayoutMode,
  columns: Int,
  sizePx: Int,
): List<ShelfCoverRequest> {
  val visibleCount = when (layoutMode) {
    BookOverviewLayoutMode.Grid -> columns.coerceAtLeast(1) * GRID_PREFETCH_ROWS
    BookOverviewLayoutMode.List -> LIST_PREFETCH_ITEMS
  }
  return visibleBooks.asSequence()
    .take(visibleCount)
    .mapNotNull { it.cover?.takeIf { uri -> uri.startsWith("file:", ignoreCase = true) }?.let { uri -> ShelfCoverRequest(uri, sizePx) } }
    .distinctBy { it.uri }
    .toList()
}

internal fun shelfWarmUpCoverUris(
  localCovers: List<String?>,
  onlineCovers: List<String?>,
  maxBooks: Int = 24,
): List<String> {
  val ordered = (localCovers + onlineCovers)
    .asSequence()
    .filterNotNull()
    .filter { it.isNotBlank() }
    .map { it.trim() }
    .distinct()
    .toList()
  val localFiles = ordered.filter { it.startsWith("file:", ignoreCase = true) }.take(maxBooks)
  val remote = ordered
    .filterNot { it.startsWith("file:", ignoreCase = true) }
    .take((maxBooks - localFiles.size).coerceAtLeast(0))
  return localFiles + remote
}

internal fun shelfCoverImageRequest(
  context: Context,
  cover: String?,
  sizePx: Int,
): ImageRequest = ImageRequest.Builder(context)
  .data(cover)
  .size(sizePx)
  .crossfade(false)
  .allowHardware(false)
  .build()

internal class ShelfCoverPrefetcher(
  private val context: Context,
  private val imageLoader: ImageLoader,
) {
  private val requested = mutableSetOf<ShelfCoverRequest>()

  suspend fun prefetch(covers: List<ShelfCoverRequest>) {
    val pending = covers.filter { requested.add(it) }
    if (pending.isEmpty()) return
    try {
      coroutineScope {
        val _ = pending.map { cover ->
          async {
            try {
              val _ = imageLoader.execute(shelfCoverImageRequest(context, cover.uri, cover.sizePx))
            } catch (e: CancellationException) {
              throw e
            } catch (_: Exception) {
              Unit
            }
          }
        }.awaitAll()
      }
    } catch (e: CancellationException) {
      requested.removeAll(pending.toSet())
      throw e
    }
  }
}
