package voice.core.online

import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import voice.core.data.BookId
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.coroutines.coroutineContext

public class OnlineTrackSource(
  public val audio: suspend () -> ResolvedStream?,
  public val subtitles: suspend () -> List<OnlineSubtitleCue>,
)

public class OnlineTrack internal constructor(
  internal val ref: OnlineChapterRef,
  internal val chapter: OnlineChapter,
  internal val source: OnlineTrackSource,
) {
  public val title: String = chapter.title.ifBlank { chapter.id }
  public val key: String = OnlineUri.build(ref.source, ref.bookId, ref.chapterId)
}

public data class ExportedTrack(
  val audio: File,
  val extras: List<File>,
  val partial: Boolean,
)

@Inject
public class OnlineTrackExporter internal constructor(
  private val catalog: OnlinePlaybackCatalog,
  private val service: OnlineSourceService,
  private val cache: OnlineChapterFileCache,
  @OnlineSourceStreamingClient private val httpClient: OkHttpClient,
  @OnlineSourceBaseUrlStore baseUrlStore: DataStore<String>,
  @OnlineSourceTokenStore tokenStore: DataStore<String>,
) {
  private val downloader = OnlineChapterDownloader(httpClient, baseUrlStore, tokenStore, cache)

  public suspend fun capture(
    bookId: BookId,
    chapterId: String,
  ): OnlineTrack? {
    val book = OnlineUri.parseBookUri(bookId.value) ?: return null
    val ref = OnlineUri.parse(chapterId) ?: return null
    if (book.source != ref.source || book.bookId != ref.bookId) return null
    val chapter = catalog.chapterFor(ref) ?: return null
    return OnlineTrack(ref, chapter, service.captureTrack(ref, chapter.order.takeIf { it > 0 }))
  }

  /** The caller owns this empty private directory and cleans it up after publishing. */
  public suspend fun prepare(
    track: OnlineTrack,
    directory: File,
  ): ExportedTrack = withContext(Dispatchers.IO) {
    require(directory.list()?.isEmpty() == true)
    val stem = trackFileStem(track.chapter.artist, track.title)
    val tmp = File(directory, "audio.part")
    val cached = try {
      cache.fileFor(track.ref).takeIf { it.length() > 0 }?.inputStream()
    } catch (_: FileNotFoundException) {
      // The auto-cache may evict this file between the length check and opening it.
      null
    }
    if (cached != null) {
      cached.use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
    } else {
      val stream = track.source.audio() ?: throw UnsupportedOperationException()
      if (OnlineHlsStreams.isHlsUrl(stream.url)) throw UnsupportedOperationException()
      if (downloader.export(track.ref, stream, tmp) != DownloadOutcome.Stored) throw IOException("Audio transfer failed")
    }
    coroutineContext.ensureActive()
    val extension = audioExtension(tmp) ?: throw UnsupportedOperationException()
    val audio = File(directory, "$stem.$extension")
    if (!tmp.renameTo(audio)) throw IOException("Could not stage audio")
    val extras = mutableListOf<File>()
    var partial = false
    suspend fun optional(save: suspend () -> File?) {
      try {
        save()?.let { extras += it }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        coroutineContext.ensureActive()
        partial = true
      }
    }
    optional {
      val lyrics = track.source.subtitles().toLrc()
      if (lyrics.isBlank()) null else File(directory, "$stem.lrc").apply { writeText(lyrics) }
    }
    if (track.chapter.cover.isNotBlank()) {
      optional { saveCover(track.chapter.cover, directory, stem) }
    }
    ExportedTrack(audio, extras, partial)
  }

  private suspend fun saveCover(
    url: String,
    directory: File,
    stem: String,
  ): File {
    // A cover can be on a different host. Never attach the audio request's headers.
    val request = Request.Builder().url(url).build()
    return httpClient.newCall(request).execute().use { response ->
      if (response.code != 200 || response.body.contentLength() > MAX_COVER_BYTES) throw IOException()
      val tmp = File(directory, "cover.part")
      val input = response.body.byteStream()
      tmp.outputStream().use { output ->
        val buffer = ByteArray(8192)
        var size = 0
        while (true) {
          coroutineContext.ensureActive()
          val count = input.read(buffer)
          if (count < 0) break
          size += count
          if (size > MAX_COVER_BYTES) throw IOException()
          output.write(buffer, 0, count)
        }
      }
      val head = tmp.signature()
      val extension = when {
        head.startsWith("\u00ff\u00d8\u00ff") -> "jpg"
        head.startsWith("\u0089PNG\r\n\u001a\n") -> "png"
        head.startsWith("RIFF") && head.startsWith("WEBP", 8) -> "webp"
        head.startsWith("GIF87a") || head.startsWith("GIF89a") -> "gif"
        else -> throw IOException()
      }
      val cover = File(directory, "$stem.$extension")
      if (!tmp.renameTo(cover)) throw IOException()
      cover
    }
  }
}

private const val MAX_COVER_BYTES = 16 * 1024 * 1024

internal fun trackFileStem(
  artist: String,
  title: String,
): String {
  val name = listOf(artist.trim(), title.trim()).filter { it.isNotEmpty() }.joinToString(" - ")
    .replace(Regex("""[\\/:*?"<>|\p{Cc}]"""), "_")
    .take(80).trimEnd { it.isHighSurrogate() }.trim { it.isWhitespace() || it == '.' }
    .ifEmpty { "Track" }
  val reserved = Regex("CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9]", RegexOption.IGNORE_CASE)
  return if (reserved.matches(name.substringBefore('.'))) "_$name" else name
}

internal fun List<OnlineSubtitleCue>.toLrc(): String = buildString {
  for (cue in this@toLrc) {
    if (cue.text.isBlank()) continue
    val ms = cue.startMs.coerceAtLeast(0)
    val time = String.format(Locale.ROOT, "[%02d:%02d.%02d]", ms / 60000, ms / 1000 % 60, ms / 10 % 100)
    cue.text.lineSequence().filter { it.isNotBlank() }.forEach { append(time).appendLine(it) }
  }
}

private fun File.signature(): String = inputStream().use { input ->
  val bytes = ByteArray(16)
  String(bytes, 0, input.read(bytes).coerceAtLeast(0), Charsets.ISO_8859_1)
}

internal fun audioExtension(file: File): String? {
  return RandomAccessFile(file, "r").use { input ->
    var offset = 0L
    var head = input.readSignature()
    if (head.startsWith("ID3")) {
      if (head.length < 10 || head[3].code !in 2..4 || (6..9).any { head[it].code > 127 }) return null
      val tagSize = (6..9).fold(0L) { size, i -> (size shl 7) + head[i].code }
      val footer = head[3].code == 4 && (head[5].code and 0x10) != 0
      offset = 10 + tagSize + if (footer) 10 else 0
      if (offset >= input.length()) return null
      input.seek(offset)
      head = input.readSignature()
    }
    audioExtension(head, input.length() - offset)
  }
}

private fun RandomAccessFile.readSignature(): String {
  val bytes = ByteArray(16)
  return String(bytes, 0, read(bytes).coerceAtLeast(0), Charsets.ISO_8859_1)
}

private fun audioExtension(
  head: String,
  available: Long,
): String? {
  val second = head.getOrNull(1)?.code ?: return null
  return when {
    head.startsWith("fLaC") -> "flac"
    head.startsWith("OggS") -> "ogg"
    head.startsWith("RIFF") && head.startsWith("WAVE", 8) -> "wav"
    head.startsWith("ftyp", 4) -> "m4a"
    head.startsWith("MAC ") -> "ape"
    head.startsWith("#!AMR") -> "amr"
    head[0].code == 0xff && (second and 0xf6) == 0xf0 -> {
      if (head.length < 7 || ((head[2].code shr 2) and 15) > 12) return null
      val headerLength = if ((second and 1) == 1) 7 else 9
      val frameLength = ((head[3].code and 3) shl 11) or (head[4].code shl 3) or (head[5].code shr 5)
      "aac".takeIf { frameLength > headerLength && frameLength <= available }
    }
    head[0].code == 0xff -> {
      val length = OnlineStreamDurationProbe.mp3FrameLength(head.toByteArray(Charsets.ISO_8859_1)) ?: return null
      "mp3".takeIf { length <= available }
    }
    else -> null
  }
}
