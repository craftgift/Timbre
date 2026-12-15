package voice.core.data.folders

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import voice.core.data.BookId
import voice.core.data.ChapterId
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

internal class TrackArtworkDiskCache(filesDir: File) {
  private val directory = File(filesDir, "track-artwork")
  private val lock = Mutex()

  suspend fun read(
    bookId: BookId,
    chapterId: ChapterId,
  ): ByteArray? = lock.withLock {
    currentCoroutineContext().ensureActive()
    val file = File(directory, fileName(bookId, chapterId))
    if (!file.isFile || file.length() !in 1..MAX_COVER_BYTES.toLong()) {
      file.delete()
      return@withLock null
    }
    val bytes = file.readBytes()
    currentCoroutineContext().ensureActive()
    if (!bytes.isSupportedArtwork()) {
      file.delete()
      return@withLock null
    }
    file.setLastModified(System.currentTimeMillis())
    bytes
  }

  suspend fun write(
    bookId: BookId,
    chapterId: ChapterId,
    bytes: ByteArray,
  ): Unit = lock.withLock {
    currentCoroutineContext().ensureActive()
    if (bytes.size !in 1..MAX_COVER_BYTES || !bytes.isSupportedArtwork() || (!directory.mkdirs() && !directory.isDirectory)) {
      return@withLock
    }
    val target = File(directory, fileName(bookId, chapterId))
    val temporary = File(directory, "${UUID.randomUUID()}.tmp")
    try {
      FileOutputStream(temporary).use { output ->
        output.write(bytes)
        output.fd.sync()
      }
      currentCoroutineContext().ensureActive()
      if (target.exists()) target.delete()
      check(temporary.renameTo(target))
      prune(target)
    } finally {
      temporary.delete()
    }
  }

  suspend fun clear(
    bookId: BookId,
    chapterId: ChapterId,
  ): Unit = lock.withLock {
    currentCoroutineContext().ensureActive()
    File(directory, fileName(bookId, chapterId)).delete()
  }

  private fun prune(keep: File) {
    val files = directory.listFiles { file -> file.isFile && file.extension == "cover" }
      ?.sortedBy(File::lastModified).orEmpty()
    var total = files.sumOf(File::length)
    var count = files.size
    for (file in files) {
      if (count <= MAX_COVERS && total <= MAX_CACHE_BYTES) break
      if (file == keep) continue
      val size = file.length()
      if (file.delete()) {
        count--
        total -= size
      }
    }
  }

  private fun fileName(
    bookId: BookId,
    chapterId: ChapterId,
  ): String {
    val key = "${bookId.value}\u0000${chapterId.value}".encodeToByteArray()
    return MessageDigest.getInstance("SHA-256").digest(key).joinToString("") { "%02x".format(it) } + ".cover"
  }

  private fun ByteArray.isSupportedArtwork(): Boolean =
    (size >= 3 && this[0] == 0xFF.toByte() && this[1] == 0xD8.toByte() && this[2] == 0xFF.toByte()) ||
      (size >= 8 && (0..7).all { this[it] == PNG_SIGNATURE[it] }) ||
      (size >= 12 && decodeToString(0, 4) == "RIFF" && decodeToString(8, 12) == "WEBP") ||
      (size >= 6 && (decodeToString(0, 6) == "GIF87a" || decodeToString(0, 6) == "GIF89a"))

  private companion object {
    const val MAX_COVER_BYTES = 4 * 1024 * 1024
    const val MAX_CACHE_BYTES = 64L * 1024 * 1024
    const val MAX_COVERS = 256
    val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
  }
}
