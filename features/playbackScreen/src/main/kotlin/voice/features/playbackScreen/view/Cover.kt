package voice.features.playbackScreen.view

import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import voice.core.data.BookId
import voice.core.ui.CoverBitmapPool
import voice.core.ui.PLAYER_COVER_DECODE_PX
import voice.core.ui.coverPlaceholder
import voice.core.ui.sharedCoverElementModifier
import java.security.MessageDigest
import voice.core.strings.R as StringsR

@Composable
internal fun Cover(
  bookId: BookId,
  onDoubleClick: () -> Unit,
  cover: Any?,
  fallbackCover: Any?,
  loading: Boolean,
  artworkKey: String? = null,
) {
  val modifier = Modifier
    .fillMaxSize()
    .sharedCoverElementModifier(bookId)
    .pointerInput(Unit) { detectTapGestures(onDoubleTap = { onDoubleClick() }) }
    .clip(RoundedCornerShape(20.dp))
    .background(MaterialTheme.colorScheme.surfaceContainer)
  Box(modifier) {
    if (artworkKey != null) {
      WebDavCover(artworkKey, bookId, cover, fallbackCover, loading)
      return@Box
    }
    val context = LocalContext.current
    var displayedCover by remember(bookId) { mutableStateOf(cover) }
    val currentCover = rememberUpdatedState(cover)
    val currentDisplayedCover = rememberUpdatedState(displayedCover)
    LaunchedEffect(bookId, cover, loading) {
      if (!loading && cover == null) displayedCover = null
    }
    // A shelf thumbnail can paint immediately while the full-size decode runs.
    val instantCoverKey = displayedCover as? String
    val instantPoolRevision = CoverBitmapPool.revision(instantCoverKey)
    val instantBitmap = remember(instantCoverKey, instantPoolRevision) {
      CoverBitmapPool.getAny(instantCoverKey)
    }
    Image(
      modifier = Modifier.fillMaxSize(),
      painter = painterResource(id = coverPlaceholder(bookId)),
      contentDescription = null,
      contentScale = ContentScale.Crop,
    )
    if (instantBitmap != null) {
      Image(
        modifier = Modifier.fillMaxSize(),
        bitmap = instantBitmap.asImageBitmap(),
        contentDescription = null,
        contentScale = ContentScale.Crop,
      )
    }
    AsyncImage(
      modifier = Modifier.fillMaxSize(),
      contentScale = ContentScale.Crop,
      model = remember(context, displayedCover) {
        ImageRequest.Builder(context)
          .data(displayedCover)
          .size(PLAYER_COVER_DECODE_PX, PLAYER_COVER_DECODE_PX)
          .crossfade(false)
          .allowHardware(false)
          .build()
      },
      error = painterResource(id = coverPlaceholder(bookId)),
      contentDescription = stringResource(id = StringsR.string.cover_title),
      onSuccess = { state ->
        if (currentDisplayedCover.value == displayedCover) {
          (state.result.drawable as? BitmapDrawable)?.bitmap?.let { bitmap ->
            instantCoverKey?.let { CoverBitmapPool.put(it, PLAYER_COVER_DECODE_PX, bitmap) }
          }
        }
      },
    )
    if (!loading && cover != null && cover != displayedCover) {
      AsyncImage(
        modifier = Modifier.size(1.dp).alpha(0F),
        model = remember(context, cover) {
          ImageRequest.Builder(context)
            .data(cover)
            .size(PLAYER_COVER_DECODE_PX, PLAYER_COVER_DECODE_PX)
            .crossfade(false)
            .allowHardware(false)
            .build()
        },
        onSuccess = { state ->
          if (currentCover.value == cover) {
            val bitmap = (state.result.drawable as? BitmapDrawable)?.bitmap
            if (bitmap != null) {
              // 预加载成功的这份解码直接进池：切主图时同步命中，不再解码第二次
              (cover as? String)?.let { CoverBitmapPool.put(it, PLAYER_COVER_DECODE_PX, bitmap) }
              displayedCover = cover
            }
          }
        },
        onError = {
          if (currentCover.value == cover) displayedCover = fallbackCover
        },
        contentDescription = null,
      )
    }
  }
}

@Composable
private fun WebDavCover(
  artworkKey: String,
  bookId: BookId,
  cover: Any?,
  fallback: Any?,
  loading: Boolean,
) {
  val context = LocalContext.current
  var bitmap by remember(artworkKey) { mutableStateOf(CoverBitmapPool.get(artworkKey, PLAYER_COVER_DECODE_PX)) }
  var missing by remember(artworkKey, cover, loading) { mutableStateOf(false) }
  LaunchedEffect(artworkKey, cover, loading, fallback) {
    if (loading) return@LaunchedEffect
    val fingerprint = if (cover is ByteArray) {
      withContext(Dispatchers.Default) {
        MessageDigest.getInstance("SHA-256").digest(cover).toHexString()
      }
    } else {
      null
    }
    if (fingerprint != null) {
      CoverBitmapPool.getMatching(artworkKey, PLAYER_COVER_DECODE_PX, fingerprint)?.let {
        bitmap = it
        return@LaunchedEffect
      }
    }
    suspend fun decode(data: Any?): android.graphics.Bitmap? {
      if (data == null) return null
      val request = ImageRequest.Builder(context)
        .data(data)
        .size(PLAYER_COVER_DECODE_PX, PLAYER_COVER_DECODE_PX)
        .allowHardware(false)
        .crossfade(false)
        .build()
      val result = context.imageLoader.execute(request) as? SuccessResult
      ensureActive()
      return (result?.drawable as? BitmapDrawable)?.bitmap
    }
    val decoded = decode(cover)
    bitmap = if (decoded != null && fingerprint != null) {
      CoverBitmapPool.put(artworkKey, PLAYER_COVER_DECODE_PX, decoded, fingerprint)
      CoverBitmapPool.getMatching(artworkKey, PLAYER_COVER_DECODE_PX, fingerprint) ?: decoded
    } else {
      CoverBitmapPool.get(artworkKey, PLAYER_COVER_DECODE_PX) ?: decoded ?: decode(fallback.takeUnless { it == cover })
    }
    missing = bitmap == null
  }
  val frame = bitmap
  val description = stringResource(StringsR.string.cover_title)
  if (frame != null) {
    Image(frame.asImageBitmap(), description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
  } else if (missing) {
    Image(painterResource(coverPlaceholder(bookId)), description, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
  }
}
