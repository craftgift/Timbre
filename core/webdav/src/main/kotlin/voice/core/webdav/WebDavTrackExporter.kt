package voice.core.webdav

import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.TrackSidecarIndex
import voice.core.data.isAudioFileName
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.ChapterRepo
import voice.core.webdav.DavSaveException.Reason
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest

public class WebDavTrack internal constructor(
  internal val book: BookId,
  internal val chapter: ChapterId,
  internal val audio: HttpUrl,
  internal val serverId: String,
  internal val binding: ByteArray,
  internal val size: Long,
) {
  internal val folder: HttpUrl = requireNotNull(audio.resolve("."))
  internal val name: String = audio.pathSegments.last()
  public val title: String = name.substringBeforeLast('.')
  public val key: String = "webdav:$serverId:${chapter.value}"

  public fun conflictsWith(folder: DavSaveFolder): Boolean {
    if (folder.serverId != serverId) return false
    val target = strictBackupUrl(folder.url) ?: return false
    return target.scheme == audio.scheme && target.host == audio.host && target.port == audio.port &&
      target.pathSegments.dropLastWhile { it.isEmpty() } == audio.pathSegments.dropLast(1)
  }
}

public class WebDavExportedTrack internal constructor(
  public val audio: File,
  public val extras: List<File>,
  public val partial: Boolean,
)

@Inject
public class WebDavTrackExporter(
  private val books: BookContentRepo,
  private val chapters: ChapterRepo,
  @WebDavServersStore private val servers: DataStore<List<WebDavServer>>,
  private val secrets: WebDavSecrets,
  private val client: WebDavClient,
) {
  public suspend fun capture(
    bookId: BookId,
    chapterId: ChapterId,
  ): WebDavTrack? = withContext(Dispatchers.IO) {
    val audio = strictBackupUrl(chapterId.value) ?: return@withContext null
    val book = strictBackupUrl(bookId.value) ?: return@withContext null
    val name = audio.pathSegments.last()
    if (!safeName(name) || !name.isAudioFileName() || name.substringBeforeLast('.', "").isBlank()) return@withContext null
    if (book != audio && book.toString().trimEnd('/') != audio.resolve(".")?.toString()?.trimEnd('/')) return@withContext null
    val content = books.get(bookId) ?: return@withContext null
    if (!content.isActive || chapterId !in content.chapters) return@withContext null
    val chapter = chapters.get(chapterId) ?: return@withContext null
    val server = source(audio) ?: return@withContext null
    WebDavTrack(bookId, chapterId, audio, server.id, server.binding(), chapter.fileSize)
  }

  private suspend fun source(audio: HttpUrl): WebDavServer? {
    val folder = audio.resolve(".")?.toString()?.toUri() ?: return null
    return servers.data.first().singleOrNull { strictBackupUrl(it.baseUrl) != null && it.matches(folder) }
  }

  private fun WebDavServer.binding(): ByteArray = MessageDigest.getInstance("SHA-256")
    .digest("$baseUrl\u0000$username\u0000$encryptedPassword\u0000$trustAllCertificates".encodeToByteArray())

  private suspend fun requireSource(track: WebDavTrack): WebDavServer {
    currentCoroutineContext().ensureActive()
    return source(track.audio)?.takeIf { it.id == track.serverId && it.binding().contentEquals(track.binding) }
      ?: throw DavSaveException(Reason.CHANGED)
  }

  /** Stages only new files in the caller's private directory. No destination credentials are used here. */
  public suspend fun prepare(
    track: WebDavTrack,
    directory: File,
  ): WebDavExportedTrack {
    val created = mutableListOf<File>()
    try {
      return withContext(Dispatchers.IO) {
        val server = requireSource(track)
        if (track.chapter !in books.get(track.book)?.chapters.orEmpty()) throw DavSaveException(Reason.CHANGED)
        val password = secrets.decrypt(server.encryptedPassword) ?: throw DavSaveException(Reason.AUTH)
        fun create(name: String): File {
          if (!safeName(name)) throw DavSaveException(Reason.UNSUPPORTED)
          val file = File(directory, name)
          if (!file.createNewFile()) throw DavSaveException(Reason.CONFLICT)
          created.add(file)
          return file
        }
        val audio = create(track.name)
        client.downloadTrackFile(server, password, track.audio.toString(), audio, track.size)
        if (!audio.hasAudioSignature()) throw DavSaveException(Reason.UNSUPPORTED)
        val extras = mutableListOf<File>()
        var partial = false
        val _ = requireSource(track)
        val files = try {
          client.listBackupResources(server, password, track.folder.toString())
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          partial = true
          emptyList()
        }
        val index = TrackSidecarIndex(files.filterNot { it.isDirectory }) { it.name }
        suspend fun extra(
          resource: WebDavResource?,
          limit: Long,
        ) {
          if (resource == null) return
          val _ = requireSource(track)
          var staged: File? = null
          try {
            val url = resource.siblingUrl(track.folder) ?: throw DavSaveException(Reason.UNSUPPORTED)
            if (resource.contentLength > limit) throw DavSaveException(Reason.UNSUPPORTED)
            val file = create(resource.name)
            staged = file
            client.downloadTrackFile(server, password, url.toString(), file, resource.contentLength, limit)
            extras.add(file)
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            val _ = staged?.delete()
            partial = true
          }
        }
        extra(index.lyrics(track.name), 512L * 1024)
        extra(index.cover(track.name), 4L * 1024 * 1024)
        val _ = requireSource(track)
        WebDavExportedTrack(audio, extras, partial)
      }
    } catch (e: Exception) {
      created.forEach { val _ = it.delete() }
      currentCoroutineContext().ensureActive()
      if (e is CancellationException || e is DavSaveException) throw e
      throw DavSaveException(if (e is IOException) Reason.NETWORK else Reason.UNSUPPORTED)
    }
  }
}

private fun safeName(name: String): Boolean = name.isNotBlank() && name.none { it in ":*?\"<>|" } &&
  name.encodeToByteArray().size <= 255 && isSafeBackupPathSegment(name)

private fun File.hasAudioSignature(): Boolean = RandomAccessFile(this, "r").use { input ->
  val bytes = ByteArray(16)
  fun head(): String = String(bytes, 0, input.read(bytes).coerceAtLeast(0), Charsets.ISO_8859_1)
  var signature = head()
  if (signature.startsWith("ID3")) {
    if (signature.length < 10 || signature[3].code !in 2..4 || (6..9).any { signature[it].code > 127 }) return false
    val size = (6..9).fold(0L) { n, i -> n * 128 + signature[i].code }
    val footer = signature[3].code == 4 && (signature[5].code and 16) != 0
    input.seek(10L + size + if (footer) 10 else 0)
    signature = head()
  }
  if (signature.length < 12) return false
  val remaining = input.length() - input.filePointer + signature.length
  val second = signature[1].code
  val third = signature[2].code
  when (extension.lowercase()) {
    "mp3", "mpga", "mp3package" -> {
      val version = (second shr 3) and 3
      if (signature[0].code != 255 || second and 0xe6 != 0xe2 || version == 1) return false
      val index = third shr 4
      val rateIndex = (third shr 2) and 3
      if (index !in 1..14 || rateIndex == 3) return false
      val bitrates = if (version == 3) {
        intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
      } else {
        intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)
      }
      val sampleRate = intArrayOf(44100, 48000, 32000)[rateIndex] / when (version) {
        3 -> 1
        2 -> 2
        else -> 4
      }
      val frame = (if (version == 3) 144000 else 72000) * bitrates[index] / sampleRate + ((third shr 1) and 1)
      remaining >= frame
    }
    "aac" -> {
      val length = ((signature[3].code and 3) shl 11) or (signature[4].code shl 3) or (signature[5].code shr 5)
      signature[0].code == 255 && second and 0xf6 == 0xf0 && (third shr 2) and 15 <= 12 && length in 8..remaining
    }
    "flac" -> signature.startsWith("fLaC")
    "m4a", "m4b", "mp4", "3gp" -> signature.startsWith("ftyp", 4)
    "ogg", "oga", "opus", "ogx" -> signature.startsWith("OggS")
    "wav" -> signature.startsWith("RIFF") && signature.startsWith("WAVE", 8)
    "webm", "mka", "mkv" -> signature.startsWith("\u001a\u0045\u00df\u00a3")
    "awb" -> signature.startsWith("#!AMR-WB\n")
    "mid" -> signature.startsWith("MThd")
    else -> false
  }
}
