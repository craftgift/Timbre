package voice.core.data.folders

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.RemoteTrackSidecarReader
import voice.core.data.TrackSidecarIndex
import voice.core.data.TrackSidecarReader
import voice.core.data.TrackSidecars
import voice.core.data.optionalTrackData
import voice.core.data.readId3Header
import voice.core.data.readTrackSidecars
import voice.core.data.toUri
import java.io.ByteArrayOutputStream
import java.io.InputStream

@SingleIn(AppScope::class)
@Inject
@ContributesBinding(AppScope::class)
public class TrackSidecarReaderImpl internal constructor(
  context: Context,
  private val remote: RemoteTrackSidecarReader,
) : TrackSidecarReader {
  private val resolver = context.contentResolver
  private val coverCache = TrackArtworkDiskCache(context.filesDir)

  @Volatile private var cached: Directory? = null

  override suspend fun cachedCover(
    bookId: BookId,
    chapterId: ChapterId,
  ): ByteArray? = withContext(Dispatchers.IO) {
    coverCache.read(bookId, chapterId)
  }

  override suspend fun cacheCover(
    bookId: BookId,
    chapterId: ChapterId,
    cover: ByteArray,
  ): Unit = withContext(Dispatchers.IO) {
    coverCache.write(bookId, chapterId, cover)
  }

  override suspend fun clearCachedCover(
    bookId: BookId,
    chapterId: ChapterId,
  ): Unit = withContext(Dispatchers.IO) {
    coverCache.clear(bookId, chapterId)
  }

  override suspend fun read(
    bookId: BookId,
    chapterId: ChapterId,
  ): TrackSidecars = withContext(Dispatchers.IO) {
    val audio = chapterId.toUri()
    val sidecars = optionalTrackData {
      when (audio.scheme) {
        "http", "https" -> remote.read(chapterId)
        "content" -> local(bookId.toUri(), audio)
        else -> null
      }
    } ?: TrackSidecars()
    sidecars
  }

  private suspend fun local(
    book: Uri,
    audio: Uri,
  ): TrackSidecars {
    val directory = optionalTrackData { directory(book, audio) }
    val audioId = runCatching { DocumentsContract.getDocumentId(audio) }.getOrNull()
    val audioEntry = audioId?.let { id -> directory?.files?.get(id) }
    val name = audioEntry?.name ?: resolver.query(
      audio,
      arrayOf(Document.COLUMN_DISPLAY_NAME),
      null,
      null,
      null,
    )?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return TrackSidecars()
    return readTrackSidecars(
      audioName = name,
      index = directory?.takeIf { audioEntry != null }?.index,
      readFile = { file, limit -> resolver.openInputStream(file.uri)?.use { it.readBounded(limit) } },
      readHeader = { resolver.openInputStream(audio)?.use { it.readId3Header() } },
    )
  }

  private suspend fun directory(
    book: Uri,
    audio: Uri,
  ): Directory? {
    val source = when {
      DocumentsContract.isTreeUri(audio) -> audio
      DocumentsContract.isTreeUri(book) -> book
      else -> return null
    }
    val tree = DocumentsContract.buildTreeDocumentUri(source.authority ?: return null, DocumentsContract.getTreeDocumentId(source))
    val audioId = runCatching { DocumentsContract.getDocumentId(audio) }.getOrNull() ?: return null
    cached?.takeIf {
      it.tree == tree && audioId in it.files && SystemClock.elapsedRealtime() - it.created < 5 * 60_000L
    }?.let { return it }
    val parent = (
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        optionalTrackData { DocumentsContract.findDocumentPath(resolver, audio)?.path?.dropLast(1)?.lastOrNull() }
      } else {
        null
      }
      ) ?: audioId.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }
      ?: if (book != audio && book.authority == audio.authority) book.folderDocumentId() else DocumentsContract.getTreeDocumentId(tree)
    val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
    val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
    val files = mutableMapOf<String, Entry>()
    val context = currentCoroutineContext()
    resolver.query(children, columns, null, null, null)?.use { cursor ->
      val id = cursor.getColumnIndexOrThrow(columns[0])
      val name = cursor.getColumnIndexOrThrow(columns[1])
      val mime = cursor.getColumnIndexOrThrow(columns[2])
      while (cursor.moveToNext()) {
        context.ensureActive()
        if (cursor.getString(mime) == Document.MIME_TYPE_DIR) continue
        val documentId = cursor.getString(id) ?: continue
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, documentId)
        files[documentId] = Entry(uri, cursor.getString(name) ?: continue)
      }
    }
    // A provider can use opaque ids and omit findDocumentPath. Never borrow a different folder's sidecars.
    if (audioId !in files) return null
    return Directory(tree, files).also { cached = it }
  }

  private class Entry(
    val uri: Uri,
    val name: String,
  )
  private class Directory(
    val tree: Uri,
    val files: Map<String, Entry>,
  ) {
    val created = SystemClock.elapsedRealtime()
    val index = TrackSidecarIndex(files.values) { it.name }
  }
}

internal suspend fun InputStream.readBounded(limit: Int): ByteArray? {
  val output = ByteArrayOutputStream()
  val buffer = ByteArray(8192)
  while (true) {
    currentCoroutineContext().ensureActive()
    val count = read(buffer, 0, minOf(buffer.size, limit - output.size() + 1))
    if (count < 0) return output.toByteArray().takeIf { it.isNotEmpty() }
    if (output.size() + count > limit) return null
    output.write(buffer, 0, count)
  }
}
