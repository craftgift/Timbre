package voice.core.webdav

import androidx.core.net.toUri
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import okhttp3.HttpUrl
import voice.core.data.ChapterId
import voice.core.data.RemoteTrackSidecarReader
import voice.core.data.TrackSidecarIndex
import voice.core.data.TrackSidecars
import voice.core.data.optionalTrackData
import voice.core.data.readTrackSidecars

@SingleIn(AppScope::class)
@Inject
@ContributesBinding(AppScope::class)
public class WebDavTrackSidecarReader internal constructor(
  private val client: WebDavClient,
  private val resolver: WebDavCredentialResolver,
  private val library: WebDavLibrary,
) : RemoteTrackSidecarReader {
  private var indexed: List<WebDavResource>? = null
  private var index: TrackSidecarIndex<WebDavResource>? = null

  override suspend fun read(chapterId: ChapterId): TrackSidecars {
    val audio = strictBackupUrl(chapterId.value) ?: return TrackSidecars()
    val folder = audio.resolve(".") ?: return TrackSidecars()
    val resolved = resolver.byUri(audio.toString().toUri()) ?: return TrackSidecars()
    val server = resolved.server
    if (!server.matches(folder.toString().toUri())) return TrackSidecars()
    val files = optionalTrackData { library.list(server.id, folder.toString()) }
    val directory = files?.let { indexFor(it) }
    val sidecars = readTrackSidecars(
      audioName = audio.pathSegments.last(),
      index = directory,
      readFile = { file, limit ->
        val url = file.siblingUrl(folder)
        if (url == null || file.contentLength > limit) {
          null
        } else {
          client.getBytes(server, resolved.password, url.toString(), limit.toLong())?.takeIf { it.isNotEmpty() }
        }
      },
      readHeader = { client.readTrackHeader(server, resolved.password, audio.toString()) },
    )
    return sidecars.confirmArtworkMissing(audio, files, directory)
  }

  @Synchronized
  private fun indexFor(files: List<WebDavResource>): TrackSidecarIndex<WebDavResource> {
    if (files === indexed) index?.let { return it }
    return TrackSidecarIndex(files.filterNot { it.isDirectory }) { it.name }.also {
      indexed = files
      index = it
    }
  }
}

internal fun TrackSidecars.confirmArtworkMissing(
  audio: HttpUrl,
  files: List<WebDavResource>?,
  index: TrackSidecarIndex<WebDavResource>?,
): TrackSidecars {
  val name = audio.pathSegments.last()
  // An indexed cover that failed to download must never invalidate an earlier copy.
  if (files == null || index == null || cover != null || index.cover(name) != null || !name.endsWith(".mp3", true)) return this
  val folder = audio.resolve(".") ?: return this
  if (files.none { it.name == name && it.siblingUrl(folder) == audio }) return this
  if (mp3Header?.hasNoPictureFrame() != true) return this
  return TrackSidecars(lyrics, cover, mp3Header, artworkMissing = true)
}

// Only a complete plain ID3v2.3/2.4 tag with valid frame boundaries can prove absence.
private fun ByteArray.hasNoPictureFrame(): Boolean {
  if (size < 10 || decodeToString(0, 3) != "ID3" || this[3].toInt() !in 3..4 || this[4].toInt() != 0 || this[5].toInt() != 0) return false
  if (id3Size(6, 7) != size - 10) return false
  val bits = if (this[3].toInt() == 4) 7 else 8
  var offset = 10
  while (offset < size && this[offset].toInt() != 0) {
    if (size - offset < 10) return false
    val id = decodeToString(offset, offset + 4)
    if (id == "APIC" || id == "SEEK" || id.any { it !in 'A'..'Z' && it !in '0'..'9' }) return false
    if (this[offset + 8].toInt() != 0 || this[offset + 9].toInt() != 0) return false
    val length = id3Size(offset + 4, bits)
    offset += 10
    if (length !in 1..(size - offset)) return false
    offset += length
  }
  return (offset until size).all { this[it].toInt() == 0 }
}

private fun ByteArray.id3Size(
  start: Int,
  bits: Int,
): Int {
  var length = 0
  for (i in start until start + 4) {
    val value = this[i].toInt() and 255
    if (value >= (1 shl bits)) return -1
    length = (length shl bits) or value
  }
  return length
}

internal fun WebDavResource.siblingUrl(folder: HttpUrl): HttpUrl? {
  val url = strictBackupUrl(url) ?: return null
  return url.takeIf { !isDirectory && it.resolve(".") == folder && it.pathSegments.last() == name }
}
