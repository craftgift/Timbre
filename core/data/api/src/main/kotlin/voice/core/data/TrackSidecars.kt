package voice.core.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.DataInputStream
import java.io.InputStream

public fun interface TrackSidecarReader {
  public suspend fun read(
    bookId: BookId,
    chapterId: ChapterId,
  ): TrackSidecars

  public suspend fun cachedCover(
    bookId: BookId,
    chapterId: ChapterId,
  ): ByteArray? = null

  public suspend fun cacheCover(
    bookId: BookId,
    chapterId: ChapterId,
    cover: ByteArray,
  ): Unit = Unit

  public suspend fun clearCachedCover(
    bookId: BookId,
    chapterId: ChapterId,
  ): Unit = Unit
}

public fun interface RemoteTrackSidecarReader {
  public suspend fun read(chapterId: ChapterId): TrackSidecars
}

public class TrackSidecars(
  public val lyrics: ByteArray? = null,
  public val cover: ByteArray? = null,
  public val mp3Header: ByteArray? = null,
  /** True only when both sidecar and embedded artwork were confirmed absent. */
  public val artworkMissing: Boolean = false,
)

/** The caller supplies regular files from a single directory. Keep case-sensitive stems intact. */
public class TrackSidecarIndex<T : Any>(
  files: Iterable<T>,
  name: (T) -> String,
) {
  private val lyrics = mutableMapOf<String, T>()
  private val covers = mutableMapOf<String, T>()

  init {
    for (file in files) {
      val filename = name(file)
      val stem = filename.substringBeforeLast('.', "")
      if (stem.isEmpty()) continue
      val extension = filename.substringAfterLast('.').lowercase()
      if (extension == "lrc") lyrics[stem] = file
      val rank = coverExtensions.indexOf(extension)
      if (rank < 0) continue
      val previous = covers[stem]
      if (previous == null || rank < coverExtensions.indexOf(name(previous).substringAfterLast('.').lowercase())) {
        covers[stem] = file
      }
    }
  }

  public fun lyrics(audioName: String): T? = lyrics[audioName.substringBeforeLast('.')]
  public fun cover(audioName: String): T? = covers[audioName.substringBeforeLast('.')]

  private companion object {
    val coverExtensions = listOf("jpg", "jpeg", "png", "webp")
  }
}

public suspend fun <T : Any> readTrackSidecars(
  audioName: String,
  index: TrackSidecarIndex<T>?,
  readFile: suspend (file: T, limit: Int) -> ByteArray?,
  readHeader: suspend () -> ByteArray?,
): TrackSidecars {
  val lyrics = index?.lyrics(audioName)?.let { optionalTrackData { readFile(it, 512 * 1024) } }
  val cover = index?.cover(audioName)?.let { optionalTrackData { readFile(it, 4 * 1024 * 1024) } }
  val header = if ((lyrics == null || cover == null) && audioName.endsWith(".mp3", ignoreCase = true)) {
    optionalTrackData { readHeader() }
  } else {
    null
  }
  return TrackSidecars(lyrics, cover, header)
}

public suspend fun <T> optionalTrackData(load: suspend () -> T?): T? = try {
  currentCoroutineContext().ensureActive()
  load()
} catch (e: CancellationException) {
  throw e
} catch (_: Exception) {
  currentCoroutineContext().ensureActive()
  null
}

public const val MAX_ID3_BYTES: Int = 4 * 1024 * 1024 + 10

/** Stop at the end of the declared tag even when a server ignores Range. */
public fun InputStream.readId3Header(): ByteArray? {
  val input = DataInputStream(this)
  val header = ByteArray(10)
  input.readFully(header)
  if (header.decodeToString(0, 3) != "ID3" || header[3].toInt() !in 2..4) return null
  var size = 0
  for (i in 6..9) {
    val value = header[i].toInt()
    if (value < 0) return null
    size = (size shl 7) or value
  }
  if (size !in 0..MAX_ID3_BYTES - header.size) return null
  return header.copyOf(size + header.size).also { input.readFully(it, header.size, size) }
}
