package voice.core.collectionSave

import android.app.Application
import android.net.Uri
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.folders.LocalSaveService
import voice.core.online.ExportedTrack
import voice.core.online.OnlineTrack
import voice.core.online.OnlineTrackExporter
import voice.core.webdav.DavSaveException
import voice.core.webdav.DavSaveFolder
import voice.core.webdav.DavSaveService
import voice.core.webdav.WebDavTrack
import voice.core.webdav.WebDavTrackExporter
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.util.UUID

@Serializable
sealed interface SaveTarget {
  val label: String

  @Serializable
  data class Local(
    val tree: String,
    override val label: String,
  ) : SaveTarget

  @Serializable
  data class Dav(
    val serverId: String,
    val binding: String,
    val url: String,
    override val label: String,
  ) : SaveTarget {
    fun folder() = DavSaveFolder(serverId, binding, url, label)
  }
}

internal object TargetSerializer : Serializer<SaveTarget?> {
  override val defaultValue: SaveTarget? = null
  override suspend fun readFrom(input: InputStream): SaveTarget? = try {
    Json.decodeFromString<SaveTarget?>(input.readBytes().decodeToString())
  } catch (e: SerializationException) {
    throw CorruptionException("Invalid collection destination", e)
  }
  override suspend fun writeTo(
    t: SaveTarget?,
    output: OutputStream,
  ) = output.write(Json.encodeToString(t).encodeToByteArray())
}

enum class SaveResult {
  SAVED,
  PARTIAL,
  RUNNING,
  CONFLICT,
  AUTH,
  CHANGED,
  UNSUPPORTED,
  UNWRITABLE,
  NETWORK,
  FAILED,
  ;

  companion object {
    fun failure(e: Exception): SaveResult = when (e) {
      is CancellationException -> throw e
      is DavSaveException -> when (e.reason) {
        DavSaveException.Reason.AUTH -> AUTH
        DavSaveException.Reason.WRITE_DENIED -> UNWRITABLE
        DavSaveException.Reason.CHANGED, DavSaveException.Reason.MISSING -> CHANGED
        DavSaveException.Reason.CONFLICT -> CONFLICT
        DavSaveException.Reason.UNSUPPORTED -> UNWRITABLE
        DavSaveException.Reason.NETWORK -> NETWORK
      }
      is FileAlreadyExistsException -> CONFLICT
      is SecurityException -> UNWRITABLE
      is UnsupportedOperationException -> UNSUPPORTED
      is java.net.SocketException, is java.net.UnknownHostException, is java.net.SocketTimeoutException -> NETWORK
      else -> FAILED
    }
  }
}

public class CapturedTrack internal constructor(
  public val key: String,
  public val title: String,
  internal val online: OnlineTrack? = null,
  internal val webDav: WebDavTrack? = null,
)

@SingleIn(AppScope::class)
class TrackSaver internal constructor(
  private val application: Application,
  private val exporter: OnlineTrackExporter,
  private val local: LocalSaveService,
  private val dav: DavSaveService,
  private val store: DataStore<SaveTarget?>,
  private val webDavTrackExporter: WebDavTrackExporter? = null,
) {
  @Inject
  constructor(
    application: Application,
    exporter: OnlineTrackExporter,
    local: LocalSaveService,
    dav: DavSaveService,
    webDavTrackExporter: WebDavTrackExporter,
  ) : this(
    application,
    exporter,
    local,
    dav,
    DataStoreFactory.create(TargetSerializer, corruptionHandler = ReplaceFileCorruptionHandler<SaveTarget?> { null }) {
      File(application.noBackupFilesDir, "collection/target.json")
    },
    webDavTrackExporter,
  )

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val selection = Mutex()
  private val transfers = Mutex()
  private val active = mutableMapOf<String, SaveTarget>()

  suspend fun current(): SaveTarget? = store.data.first()

  public suspend fun capture(
    bookId: BookId,
    chapterId: ChapterId,
  ): CapturedTrack? {
    exporter.capture(bookId, chapterId.value)?.let { return CapturedTrack(it.key, it.title, online = it) }
    val webDav = webDavTrackExporter?.capture(bookId, chapterId) ?: return null
    return CapturedTrack(webDav.key, webDav.title, webDav = webDav)
  }

  suspend fun select(uri: Uri): SaveTarget = selectTarget { SaveTarget.Local(uri.toString(), local.select(uri)) }

  suspend fun select(folder: DavSaveFolder): SaveTarget {
    dav.check(folder)
    return selectTarget { SaveTarget.Dav(folder.serverId, folder.binding, folder.url, folder.label) }
  }

  private suspend fun selectTarget(create: suspend () -> SaveTarget): SaveTarget = selection.withLock {
    val old = current()
    withContext(NonCancellable) {
      val next = create()
      try {
        store.updateData { next }
      } catch (e: Exception) {
        releaseUnused(next, old)
        throw e
      }
      releaseUnused(old, next)
      next
    }
  }

  private suspend fun releaseUnused(
    previous: SaveTarget?,
    selected: SaveTarget?,
  ) {
    if (previous !is SaveTarget.Local || previous.tree == (selected as? SaveTarget.Local)?.tree) return
    if (active.values.any { it is SaveTarget.Local && it.tree == previous.tree }) return
    // A provider may have revoked the old grant already. The new selection is committed.
    try {
      local.release(Uri.parse(previous.tree))
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      return
    }
  }

  // Playback screens can disappear during a transfer. The app owns the task and its staging files.
  @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
  public suspend fun save(
    track: CapturedTrack,
    target: SaveTarget,
  ): Deferred<SaveResult> = selection.withLock {
    if (track.key in active) return@withLock CompletableDeferred(SaveResult.RUNNING)
    active[track.key] = target
    // Even a cancellation before IO dispatch must enter the finally block and release the grant.
    scope.async(start = CoroutineStart.ATOMIC) {
      try {
        transfers.withLock { publish(track, target) }
      } catch (e: Exception) {
        SaveResult.failure(e)
      } finally {
        withContext(NonCancellable) {
          selection.withLock {
            active.remove(track.key)
            if (target is SaveTarget.Local) releaseUnused(target, current())
          }
        }
      }
    }
  }

  private suspend fun publish(
    track: CapturedTrack,
    target: SaveTarget,
  ): SaveResult {
    val remote = track.webDav
    if (remote != null && target is SaveTarget.Dav && remote.conflictsWith(target.folder())) return SaveResult.CONFLICT
    when (target) {
      is SaveTarget.Local -> local.check(Uri.parse(target.tree))
      is SaveTarget.Dav -> dav.check(target.folder())
    }
    val directory = File(application.cacheDir, "collection/${UUID.randomUUID()}")
    check(directory.mkdirs())
    try {
      val exported = when {
        track.online != null -> exporter.prepare(track.online, directory)
        remote != null -> try {
          webDavTrackExporter!!.prepare(remote, directory).let { ExportedTrack(it.audio, it.extras, it.partial) }
        } catch (e: DavSaveException) {
          if (e.reason == DavSaveException.Reason.UNSUPPORTED) return SaveResult.UNSUPPORTED
          throw e
        }
        else -> error("Captured track has no source")
      }
      val files = if (remote == null) exported.embedMp3Extras() else exported
      suspend fun write(file: File) {
        when (target) {
          is SaveTarget.Local -> local.write(Uri.parse(target.tree), file, file.mediaType())
          is SaveTarget.Dav -> dav.write(target.folder(), file.name, file, file.mediaType())
        }
      }
      write(files.audio)
      var partial = files.partial
      for (file in files.extras) {
        try {
          write(file)
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          partial = true
        }
      }
      return if (partial) SaveResult.PARTIAL else SaveResult.SAVED
    } finally {
      val _ = directory.deleteRecursively()
    }
  }
}

private fun File.mediaType(): String = when (extension.lowercase()) {
  "m4a" -> "audio/mp4"
  "mp3" -> "audio/mpeg"
  "ape" -> "audio/x-ape"
  "jpg", "jpeg" -> "image/jpeg"
  "webp", "gif", "png" -> "image/$extension"
  "lrc" -> "application/octet-stream"
  else -> "audio/$extension"
}
