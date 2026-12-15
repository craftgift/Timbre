package voice.core.ui

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.request.ImageRequest
import voice.core.data.BookId
import voice.core.data.ChapterId

/**
 * Process-lifetime pool of already-decoded cover bitmaps, keyed by uri and
 * decode size.
 *
 * `AsyncImage` always shows its placeholder for at least one frame - even on
 * a Coil memory-cache hit - which reads as the cover "popping in" after every
 * app start and navigation. Serving the previously decoded bitmap
 * synchronously removes that flash entirely; the async decode then paints
 * over it invisibly.
 *
 * Staleness semantics deliberately match the image loader: cover files are
 * rewritten under a stable path and last-modified keys are disabled, so both
 * caches serve the decode from whenever the bitmap was first loaded.
 */
public fun trackArtworkCoverKey(
  bookId: BookId,
  chapterId: ChapterId,
): String = "track-artwork:${bookId.value}:${chapterId.value}"

public object CoverBitmapPool {
  private const val MAX_ENTRIES = 64
  private const val MAX_BYTES = 48 * 1024 * 1024
  private data class Key(
    val uri: String,
    val sizePx: Int,
  )
  private data class Entry(
    val bitmap: Bitmap,
    val fingerprint: String?,
  )
  private val bitmaps = LinkedHashMap<Key, Entry>(32, 0.75F, true)
  private var version = 0
  private val revisions = mutableStateMapOf<String, Int>()
  private var bytes = 0L

  public fun revision(uri: String?): Int = uri?.let { revisions[it] } ?: 0

  public fun get(
    uri: String?,
    sizePx: Int,
  ): Bitmap? {
    if (uri == null) return null
    synchronized(bitmaps) { return bitmaps[Key(uri, sizePx)]?.bitmap }
  }

  public fun getMatching(
    uri: String,
    sizePx: Int,
    fingerprint: String,
  ): Bitmap? = synchronized(bitmaps) {
    bitmaps[Key(uri, sizePx)]?.takeIf { it.fingerprint == fingerprint }?.bitmap
  }

  /** Any cached decode of [uri], regardless of size (a shelf thumbnail serving as the player's instant first frame). */
  public fun getAny(uri: String?): Bitmap? {
    if (uri == null) return null
    synchronized(bitmaps) {
      val key = bitmaps.keys.firstOrNull { it.uri == uri } ?: return null
      return bitmaps[key]?.bitmap
    }
  }

  public fun remove(uri: String) {
    synchronized(bitmaps) {
      bitmaps.keys.filter { it.uri == uri }.forEach { bytes -= bitmaps.remove(it)!!.bitmap.byteCount }
      revisions.remove(uri)
    }
  }

  public fun put(
    uri: String,
    sizePx: Int,
    bitmap: Bitmap,
    fingerprint: String? = null,
  ) {
    // Coil 2 把返回的 Bitmap 同时放进自己的内存缓存，且淘汰后可能回收复用
    // （复用会清空像素）。池里必须持有自己的副本，否则会出现空白/串图。
    val copy = bitmap.config?.let { runCatching { bitmap.copy(it, false) }.getOrNull() } ?: return
    if (copy.byteCount > MAX_BYTES) {
      copy.recycle()
      return
    }
    synchronized(bitmaps) {
      val key = Key(uri, sizePx)
      bitmaps.put(key, Entry(copy, fingerprint))?.let { bytes -= it.bitmap.byteCount }
      bytes += copy.byteCount
      revisions[uri] = ++version
      while (bitmaps.size > MAX_ENTRIES || bytes > MAX_BYTES) {
        val eldestKey = bitmaps.keys.first()
        // 只从池里摘除引用，不 recycle：正在组合的 Composable 可能还画着这份
        // 位图（滚动中的卡片），recycle 会直接崩 "recycled bitmap"，交给 GC。
        bitmaps.remove(eldestKey)?.let { bytes -= it.bitmap.byteCount }
        if (bitmaps.keys.any { it.uri == eldestKey.uri }) {
          revisions[eldestKey.uri] = ++version
        } else {
          revisions.remove(eldestKey.uri)
        }
      }
    }
  }
}

/**
 * Cover image that paints the pooled bitmap of a previous decode synchronously
 * when available, and falls back to a regular [AsyncImage] load otherwise.
 */
@Composable
public fun SeamlessCoverImage(
  uri: String?,
  sizePx: Int,
  modifier: Modifier = Modifier,
  contentScale: ContentScale = ContentScale.Crop,
  error: Painter? = null,
  contentDescription: String? = null,
) {
  val context = LocalContext.current
  val poolRevision = CoverBitmapPool.revision(uri)
  val cached = remember(uri, sizePx, poolRevision) { CoverBitmapPool.get(uri, sizePx) }
  if (cached != null) {
    Image(
      bitmap = cached.asImageBitmap(),
      contentScale = contentScale,
      contentDescription = contentDescription,
      modifier = modifier,
    )
    return
  }
  AsyncImage(
    modifier = modifier,
    contentScale = contentScale,
    model = ImageRequest.Builder(context)
      .data(uri)
      .size(sizePx)
      .crossfade(false)
      // 硬件位图无法 copy 进池（put 的副本会失败），也不该被 Coil 的位图池回收复用
      .allowHardware(false)
      .build(),
    placeholder = error,
    error = error,
    contentDescription = contentDescription,
    onSuccess = { state ->
      val bitmap = (state.result.drawable as? BitmapDrawable)?.bitmap
      if (bitmap != null && uri != null) {
        CoverBitmapPool.put(uri, sizePx, bitmap)
      }
    },
  )
}
