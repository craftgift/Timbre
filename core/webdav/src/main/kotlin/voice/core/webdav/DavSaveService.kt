package voice.core.webdav

import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import voice.core.webdav.DavSaveException.Reason
import java.io.File
import java.io.IOException
import java.security.MessageDigest

public data class DavSaveFolder(
  val serverId: String,
  val binding: String,
  val url: String,
  val label: String,
)

public class DavSaveException(public val reason: Reason) : IOException() {
  public enum class Reason { AUTH, WRITE_DENIED, CHANGED, CONFLICT, UNSUPPORTED, NETWORK, MISSING }
}

@Inject
public class DavSaveService(
  @WebDavServersStore private val store: DataStore<List<WebDavServer>>,
  private val secrets: WebDavSecrets,
  private val client: WebDavClient,
) {
  public suspend fun servers(): List<DavSaveFolder> = operation {
    store.data.first().mapNotNull { it.root() }
  }

  public suspend fun children(folder: DavSaveFolder): List<DavSaveFolder> = operation {
    val (server, password) = resolve(folder)
    client.listBackupResources(server, password, folder.url).mapNotNull { entry ->
      if (!entry.isDirectory) return@mapNotNull null
      val child = directoryUrl(entry.url) ?: return@mapNotNull null
      if (!child.startsWith(folder.url)) return@mapNotNull null
      val segment = child.removePrefix(folder.url).trimEnd('/')
      if (segment.isEmpty() || '/' in segment) return@mapNotNull null
      folder.copy(url = child, label = entry.name)
    }
  }

  public suspend fun check(folder: DavSaveFolder): Unit = operation {
    val (server, password) = resolve(folder)
    val entry = client.saveFolderResource(server, password, folder.url)
    if (entry == null || !entry.isDirectory || directoryUrl(entry.url) != folder.url) throw DavSaveException(Reason.MISSING)
  }

  public suspend fun write(
    folder: DavSaveFolder,
    name: String,
    file: File,
    mime: String,
  ): Unit = operation {
    if (name.isBlank() || !isSafeBackupPathSegment(name)) throw DavSaveException(Reason.UNSUPPORTED)
    val (server, password) = resolve(folder)
    val url = checkNotNull(strictBackupUrl(folder.url)).newBuilder().addPathSegment(name).build()
    var committing = false
    try {
      client.saveFile(server, password, url.toString(), file.asRequestBody(mime.toMediaType())) {
        if (resolve(folder).password != password) throw DavSaveException(Reason.CHANGED)
        committing = true
        true
      }
    } catch (e: WebDavException.Http) {
      if (e.code != 412 || !committing) throw e
      if (resolve(folder).password != password) throw DavSaveException(Reason.CHANGED)
      val existing = try {
        client.saveFolderResource(server, password, url.toString())
      } catch (_: WebDavException.NotFound) {
        null
      }
      if (existing != null && strictBackupUrl(existing.url) == url) throw DavSaveException(Reason.CONFLICT)
      throw DavSaveException(Reason.UNSUPPORTED)
    }
    client.invalidateListingsForServer(server.id)
  }

  private suspend fun resolve(folder: DavSaveFolder): WebDavCredentialResolver.Resolved {
    val server = store.data.first().singleOrNull { it.id == folder.serverId } ?: throw DavSaveException(Reason.CHANGED)
    val root = server.root() ?: throw DavSaveException(Reason.CHANGED)
    if (root.binding != folder.binding || directoryUrl(folder.url) != folder.url || !folder.url.startsWith(root.url)) {
      throw DavSaveException(Reason.CHANGED)
    }
    val password = secrets.decrypt(server.encryptedPassword) ?: throw DavSaveException(Reason.AUTH)
    return WebDavCredentialResolver.Resolved(server, password)
  }

  private fun WebDavServer.root(): DavSaveFolder? {
    val url = directoryUrl(baseUrl) ?: return null
    val binding = MessageDigest.getInstance("SHA-256").digest("$url\u0000$username".toByteArray())
      .joinToString("") { "%02x".format(it) }
    return DavSaveFolder(id, binding, url, name)
  }

  private fun directoryUrl(value: String): String? = strictBackupUrl(value)?.toString()?.trimEnd('/')?.plus("/")

  private suspend fun <T> operation(block: suspend () -> T): T = withContext(Dispatchers.IO) {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: DavSaveException) {
      throw e
    } catch (e: Exception) {
      val reason = when (e) {
        is WebDavException.Auth -> Reason.AUTH
        is WebDavException.Forbidden -> Reason.WRITE_DENIED
        is WebDavException.NotFound -> Reason.MISSING
        is WebDavException.Http -> when (e.code) {
          401 -> Reason.AUTH
          403 -> Reason.WRITE_DENIED
          404, 409, 410 -> Reason.MISSING
          412 -> Reason.UNSUPPORTED
          405, 501, in 300..399 -> Reason.UNSUPPORTED
          else -> Reason.NETWORK
        }
        is IllegalArgumentException -> Reason.UNSUPPORTED
        else -> Reason.NETWORK
      }
      throw DavSaveException(reason)
    }
  }
}
