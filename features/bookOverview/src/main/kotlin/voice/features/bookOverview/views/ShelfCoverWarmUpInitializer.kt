package voice.features.bookOverview.views

import android.app.Application
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import androidx.datastore.core.DataStore
import coil.imageLoader
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.repo.BookRepository
import voice.core.initializer.AppInitializer
import voice.core.logging.api.Logger
import voice.core.online.OnlineBook
import voice.core.online.OnlineSourceBooksStore
import voice.core.ui.CoverBitmapPool
import java.io.File
import java.net.URI
import kotlin.math.roundToInt

/**
 * 冷启动时书架封面闪占位图：进程一死，内存封面池（CoverBitmapPool）就空了，
 * 而 AsyncImage 即使命中任何缓存也至少要闪一帧占位图。
 *
 * 本地书与在线书使用不同的存储，但预热必须覆盖两者：本地书封面在 Room 中，
 * 在线书封面在 onlineBooks DataStore 中，且通常已经本地化为 online_covers 文件。
 */
@ContributesIntoSet(AppScope::class)
@Inject
class ShelfCoverWarmUpInitializer(
  private val bookRepository: BookRepository,
  @OnlineSourceBooksStore private val onlineBooksStore: DataStore<List<OnlineBook>>,
  dispatcherProvider: DispatcherProvider,
) : AppInitializer {

  private val scope = MainScope(dispatcherProvider)

  override fun onAppStart(application: Application) {
    val density = application.resources.displayMetrics.density
    val gridPx = (180f * density).roundToInt()
    val listPx = (76f * density).roundToInt()
    val warmDecodePx = (90f * density).roundToInt()
    scope.launch(Dispatchers.IO) {
      val startedAt = SystemClock.elapsedRealtime()
      val localCoversDeferred = async {
        runCatching { bookRepository.all() }
          .getOrDefault(emptyList())
          .mapNotNull { it.content.coverUrl }
      }
      val onlineCovers = runCatching { onlineBooksStore.data.first() }
        .onFailure { Logger.w(it, "Shelf cover warm-up could not read online books") }
        .getOrDefault(emptyList())
        .map { it.cover }
      val onlineUris = shelfWarmUpCoverUris(emptyList(), onlineCovers)
      Logger.d("Shelf cover warm-up online sources: ${onlineCovers.size}, uris=${onlineUris.size}")
      val priorityOnlineUris = onlineUris.take(PRIORITY_BOOKS)
      var warmed = warmLocalCovers(application, priorityOnlineUris, gridPx, listPx, warmDecodePx)
      Logger.d("Shelf cover warm-up priority finished: warmed=$warmed, elapsed=${SystemClock.elapsedRealtime() - startedAt}ms")

      val localCovers = localCoversDeferred.await()
      val localUris = shelfWarmUpCoverUris(localCovers, emptyList())
        .filterNot { it in onlineUris }
      Logger.d("Shelf cover warm-up local sources: ${localCovers.size}, uris=${localUris.size}")
      warmed += warmLocalCovers(application, localUris, gridPx, listPx, warmDecodePx)
      warmed += warmLocalCovers(application, onlineUris.drop(PRIORITY_BOOKS), gridPx, listPx, warmDecodePx)

      val remoteUris = (onlineUris + localUris)
        .filterNot { it.startsWith("file:", ignoreCase = true) }
        .distinct()
      warmed += warmRemoteCovers(application, remoteUris, gridPx, warmDecodePx)
      Logger.d("Shelf cover warm-up finished: warmed=$warmed, elapsed=${SystemClock.elapsedRealtime() - startedAt}ms")
    }
  }

  private suspend fun warmLocalCovers(
    application: Application,
    uris: List<String>,
    gridPx: Int,
    listPx: Int,
    decodePx: Int,
  ): Int {
    return coroutineScope {
      uris
        .filter { it.startsWith("file:", ignoreCase = true) }
        .map { uri ->
          async {
            val bitmap = decode(application, uri, decodePx) ?: return@async 0
            CoverBitmapPool.put(uri, gridPx, bitmap)
            CoverBitmapPool.put(uri, listPx, bitmap)
            1
          }
        }
        .awaitAll()
        .sum()
    }
  }

  private suspend fun warmRemoteCovers(
    application: Application,
    uris: List<String>,
    gridPx: Int,
    decodePx: Int,
  ): Int {
    return coroutineScope {
      uris
        .map { uri ->
          async {
            val bitmap = decode(application, uri, decodePx) ?: return@async 0
            CoverBitmapPool.put(uri, gridPx, bitmap)
            1
          }
        }
        .awaitAll()
        .sum()
    }
  }

  private suspend fun decode(
    application: Application,
    uri: String,
    sizePx: Int,
  ): android.graphics.Bitmap? {
    if (uri.startsWith("file:", ignoreCase = true) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val file = runCatching { File(URI(uri)) }.getOrNull() ?: return null
      return decodeLocal(file, sizePx)
    }
    val result = runCatching {
      application.imageLoader.execute(shelfCoverImageRequest(application, uri, sizePx))
    }.getOrNull() ?: return null
    return (result.drawable as? BitmapDrawable)?.bitmap
  }

  private fun decodeLocal(
    file: File,
    sizePx: Int,
  ): android.graphics.Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
      val size = info.size
      val scale = minOf(sizePx / size.width.toFloat(), sizePx / size.height.toFloat()).coerceAtMost(1f)
      if (scale < 1f) {
        decoder.setTargetSize(
          (size.width * scale).roundToInt().coerceAtLeast(1),
          (size.height * scale).roundToInt().coerceAtLeast(1),
        )
      }
    }
  }.getOrNull()

  private companion object {
    const val PRIORITY_BOOKS = 4
  }
}
