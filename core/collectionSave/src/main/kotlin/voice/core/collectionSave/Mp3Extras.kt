package voice.core.collectionSave

import voice.core.online.ExportedTrack
import java.io.DataInputStream
import java.io.File
import java.io.IOException

private const val MAX_TAG_BYTES = 4 * 1024 * 1024
private const val MAX_LRC_BYTES = 512 * 1024
private val protectedFrames = setOf("CHAP", "CTOC", "ASPI", "SEEK", "SIGN")

/** Returns raw APIC/USLT payloads from a complete plain ID3v2.3 or v2.4 tag at byte zero. */
public fun id3ArtworkAndLyrics(header: ByteArray): Map<String, ByteArray> {
  if (header.size < 10 || header.decodeToString(0, 3) != "ID3") return emptyMap()
  val size = header.sizeAt(6, 7)
  if (size !in 0..(MAX_TAG_BYTES - 10) || size > header.size - 10) return emptyMap()
  val tag = DataInputStream(header.inputStream()).readTag() ?: return emptyMap()
  return tag.frames.mapValues { (_, range) -> tag.body.copyOfRange(range.first, range.last + 1) }
}

/** Only write a new staging copy. Keep the original and its sidecars available on failure. */
internal fun ExportedTrack.embedMp3Extras(): ExportedTrack {
  if (audio.extension != "mp3" || extras.isEmpty()) return this
  return try {
    DataInputStream(audio.inputStream().buffered()).use { input ->
      val tag = input.readTag() ?: return this
      if (!tag.writable) return this
      val additions = extras.mapNotNull { file ->
        val id = if (file.extension == "lrc") "USLT" else "APIC"
        if (id in tag.frames) return@mapNotNull null
        val payload = file.payload(tag.version) ?: return@mapNotNull null
        Addition(file, id, payload)
      }.distinctBy { it.id }
      val size = tag.used + additions.sumOf { 10 + it.payload.size }
      if (additions.isEmpty() || size > MAX_TAG_BYTES - 10) return this
      val directory = File(audio.parentFile, "tagged")
      if (!directory.mkdir()) return this
      val tagged = File(directory, audio.name)
      tagged.outputStream().buffered().use { output ->
        output.write("ID3".encodeToByteArray())
        output.write(byteArrayOf(tag.version.toByte(), 0, 0))
        output.write(size.encodedSize(7))
        output.write(tag.body, 0, tag.used)
        for (frame in additions) {
          output.write(frame.id.encodeToByteArray())
          output.write(frame.payload.size.encodedSize(if (tag.version == 4) 7 else 8))
          output.write(byteArrayOf(0, 0))
          output.write(frame.payload)
        }
        input.copyTo(output)
      }
      copy(audio = tagged, extras = extras - additions.map { it.file }.toSet())
    }
  } catch (_: IOException) {
    this
  }
}

private data class Addition(
  val file: File,
  val id: String,
  val payload: ByteArray,
)
private data class Tag(
  val version: Int,
  val body: ByteArray,
  val used: Int,
  val frames: Map<String, IntRange>,
  val writable: Boolean,
)

private fun DataInputStream.readTag(): Tag? {
  mark(10)
  val header = ByteArray(10).also { readFully(it) }
  if (header.decodeToString(0, 3) != "ID3") {
    reset()
    return Tag(4, byteArrayOf(), 0, emptyMap(), true)
  }
  // The exporter already verified the MPEG frame. Decline complex tags and offset-bearing frames.
  val version = header[3].toInt()
  if (version !in 3..4 || header[4].toInt() != 0 || header[5].toInt() != 0) return null
  val size = header.sizeAt(6, 7)
  if (size !in 0..(MAX_TAG_BYTES - 10)) return null
  val body = ByteArray(size).also { readFully(it) }
  val frames = mutableMapOf<String, IntRange>()
  var writable = true
  var offset = 0
  while (offset < size && body[offset].toInt() != 0) {
    if (size - offset < 10) return null
    val id = body.decodeToString(offset, offset + 4)
    if (id.any { it !in 'A'..'Z' && it !in '0'..'9' }) return null
    if (id in protectedFrames) writable = false
    if (body[offset + 8].toInt() != 0 || body[offset + 9].toInt() != 0) return null
    val length = body.sizeAt(offset + 4, if (version == 4) 7 else 8)
    offset += 10
    if (length !in 1..(size - offset)) return null
    if ((id == "APIC" || id == "USLT") && id !in frames) frames[id] = offset until (offset + length)
    offset += length
  }
  if ((offset until size).any { body[it].toInt() != 0 }) return null
  return Tag(version, body, offset, frames, writable)
}

private fun ByteArray.sizeAt(
  start: Int,
  bits: Int,
): Int {
  var size = 0
  for (i in start until start + 4) {
    val value = this[i].toInt() and 255
    if (value >= (1 shl bits)) return -1
    size = (size shl bits) or value
  }
  return size
}

private fun Int.encodedSize(bits: Int) = ByteArray(4) { ((this ushr ((3 - it) * bits)) and ((1 shl bits) - 1)).toByte() }

private fun File.payload(version: Int): ByteArray? {
  if (extension == "lrc") {
    if (length() !in 1L..MAX_LRC_BYTES.toLong()) return null
    val lyrics = readText()
    if ('\u0000' in lyrics) return null
    return if (version == 4) {
      "\u0003und\u0000".encodeToByteArray() + lyrics.encodeToByteArray()
    } else {
      "\u0001und\u0000\u0000".encodeToByteArray() + lyrics.toByteArray(Charsets.UTF_16)
    }
  }
  if (length() !in 1L..MAX_TAG_BYTES.toLong()) return null
  val mime = when (extension.lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png", "webp", "gif" -> "image/$extension"
    else -> return null
  }
  return "\u0000$mime\u0000\u0003\u0000".encodeToByteArray() + readBytes()
}
