package voice.core.data.folders

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.FileAlreadyExistsException

private const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

// Android shares a single persisted grant across the shelf and the save destination.
internal val folderGrantMutex: Mutex = Mutex()

internal fun Uri.registrationGrant(): Uri = if (DocumentsContract.isTreeUri(this)) {
  DocumentsContract.buildTreeDocumentUri(requireNotNull(authority), DocumentsContract.getTreeDocumentId(this))
} else {
  this
}

internal fun ContentResolver.readableFolderGrants(): Set<Uri> = persistedUriPermissions
  .filter { it.isReadPermission }.mapTo(mutableSetOf()) { it.uri }

internal fun Uri.neededBy(
  entry: Uri,
  readableGrants: Set<Uri>,
): Boolean {
  if (this == entry) return true
  if (!coversRegistration(entry)) return false
  // A migrated document uses its encoded tree, even when its document ID is opaque.
  val owner = entry.registrationGrant()
  return owner == this || (entry !in readableGrants && owner !in readableGrants)
}

internal fun Uri.coversRegistration(entry: Uri): Boolean {
  if (this == entry) return true
  if (authority != entry.authority || scheme != entry.scheme || !DocumentsContract.isTreeUri(this)) return false
  val treeId = DocumentsContract.getTreeDocumentId(this)
  if (DocumentsContract.isTreeUri(entry) && DocumentsContract.getTreeDocumentId(entry) == treeId) return true
  val id = runCatching { entry.folderDocumentId() }.getOrNull() ?: return false
  return id == treeId || id.startsWith("$treeId/")
}

internal fun ContentResolver.releaseFolderGrant(uri: Uri) {
  try {
    releasePersistableUriPermission(uri, READ_WRITE)
  } catch (_: SecurityException) {
    // Revoked grants and migrated children have no direct permission to release.
  }
}

@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
public class LocalSaveServiceImpl internal constructor(
  context: Context,
  private val folders: AudiobookFolders,
  @LocalSaveGrantsStore private val grants: DataStore<Set<@JvmSuppressWildcards Uri>>,
) : LocalSaveService {
  private val resolver = context.contentResolver
  private val writes = Mutex()

  override suspend fun select(uri: Uri): String = io {
    val name = directoryName(uri)
    folderGrantMutex.withLock {
      val previous = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
      resolver.takePersistableUriPermission(uri, READ_WRITE)
      try {
        requireGrant(uri)
        val _ = grants.updateData { it + uri }
      } catch (failure: Exception) {
        if (previous == null) resolver.releaseFolderGrant(uri)
        throw failure
      }
    }
    name
  }

  override suspend fun release(uri: Uri): Unit = io {
    writes.withLock {
      folderGrantMutex.withLock {
        if (uri !in grants.data.first()) return@io
        val registered = folders.snapshot().first().registeredUris.values
        val readable = resolver.readableFolderGrants()
        val needed = registered.any { entries -> entries.any { uri.neededBy(it, readable) } }
        val _ = grants.updateData { it - uri }
        if (!needed) {
          resolver.releaseFolderGrant(uri)
        }
      }
    }
  }

  override suspend fun check(uri: Uri): Unit = io {
    requireGrant(uri)
    val _ = directoryName(uri)
  }

  private fun requireGrant(uri: Uri) {
    if (resolver.persistedUriPermissions.none { it.uri == uri && it.isReadPermission && it.isWritePermission }) {
      throw SecurityException("Missing persisted folder permission")
    }
  }

  private fun directoryName(uri: Uri): String {
    if (!DocumentsContract.isTreeUri(uri)) throw SecurityException("Invalid folder")
    try {
      query(uri.toRegisteredFolderDocumentUri(), Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS).use {
        if (!it.moveToFirst() || it.getString(1) != Document.MIME_TYPE_DIR || it.getInt(2) and Document.FLAG_DIR_SUPPORTS_CREATE == 0) {
          throw SecurityException("Folder missing or read-only")
        }
        return it.getString(0).orEmpty().ifBlank { DocumentsContract.getTreeDocumentId(uri) }
      }
    } catch (e: FileNotFoundException) {
      throw SecurityException("Folder unavailable", e)
    }
  }

  override suspend fun write(
    uri: Uri,
    file: File,
    mime: String,
  ): Unit = io {
    writes.withLock {
      requireGrant(uri)
      val _ = directoryName(uri)
      val folder = uri.toRegisteredFolderDocumentUri()
      val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
      query(children, Document.COLUMN_DISPLAY_NAME).use { cursor ->
        while (cursor.moveToNext()) {
          if (file.name == cursor.getString(0)) throw FileAlreadyExistsException(file.name)
        }
      }
      val created = DocumentsContract.createDocument(resolver, folder, mime, file.name)
        ?: throw IOException("Cannot create document")
      try {
        // A provider may silently append a suffix when another writer wins the race.
        query(created, Document.COLUMN_DISPLAY_NAME).use {
          if (!it.moveToFirst()) throw IOException("Created document unavailable")
          if (it.getString(0) != file.name) throw FileAlreadyExistsException(file.name)
        }
        val job = currentCoroutineContext()
        file.inputStream().use { input ->
          val stream = resolver.openOutputStream(created) ?: throw IOException("Cannot open document")
          stream.use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
              job.ensureActive()
              val count = input.read(buffer)
              if (count < 0) break
              output.write(buffer, 0, count)
            }
          }
        }
      } catch (failure: Exception) {
        val _ = runCatching { DocumentsContract.deleteDocument(resolver, created) }
        throw failure
      }
    }
  }

  private fun query(
    uri: Uri,
    vararg columns: String,
  ): Cursor {
    val cursor = resolver.query(uri, columns, null, null, null) ?: throw IOException("Folder provider unavailable")
    if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) || cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) {
      cursor.close()
      throw IOException("Incomplete provider response")
    }
    return cursor
  }

  private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) {
    try {
      block()
    } catch (e: RuntimeException) {
      if (e is CancellationException || e is SecurityException) throw e
      throw IOException("Storage provider error", e)
    }
  }
}
