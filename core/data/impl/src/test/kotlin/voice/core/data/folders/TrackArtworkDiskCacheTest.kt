package voice.core.data.folders

import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TrackArtworkDiskCacheTest {
  @Test
  fun `artwork survives a new cache instance and is isolated by book and chapter`() = runTest {
    val root = createTempDirectory("track-artwork").toFile()
    try {
      val first = TrackArtworkDiskCache(root)
      val book = voice.core.data.BookId("content://book/a")
      val chapter = voice.core.data.ChapterId("content://book/a/one.mp3")
      val image = png(1)
      first.write(book, chapter, image)

      val reopened = TrackArtworkDiskCache(root)
      assertEquals(image.toList(), reopened.read(book, chapter)?.toList())
      assertNull(reopened.read(voice.core.data.BookId("content://book/b"), chapter))
      assertNull(reopened.read(book, voice.core.data.ChapterId("content://book/a/two.mp3")))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test
  fun `clear is persistent idempotent and scoped to one book and chapter`() = runTest {
    val root = createTempDirectory("track-artwork-clear").toFile()
    try {
      val cache = TrackArtworkDiskCache(root)
      val book = voice.core.data.BookId("https://example.org/a")
      val otherBook = voice.core.data.BookId("https://example.org/b")
      val chapter = voice.core.data.ChapterId("https://example.org/a/one.mp3")
      val otherChapter = voice.core.data.ChapterId("https://example.org/a/two.mp3")
      cache.write(book, chapter, png(1))
      cache.write(book, otherChapter, png(2))
      cache.write(otherBook, chapter, png(3))
      repeat(2) { cache.clear(book, chapter) }
      val reopened = TrackArtworkDiskCache(root)
      assertNull(reopened.read(book, chapter))
      assertEquals(png(2).toList(), reopened.read(book, otherChapter)?.toList())
      assertEquals(png(3).toList(), reopened.read(otherBook, chapter)?.toList())
    } finally {
      root.deleteRecursively()
    }
  }

  @Test
  fun `cache stays bounded and retains most recent artwork`() = runTest {
    val root = createTempDirectory("track-artwork-limit").toFile()
    try {
      val cache = TrackArtworkDiskCache(root)
      val book = voice.core.data.BookId("content://book/a")
      repeat(280) { index ->
        cache.write(book, voice.core.data.ChapterId("content://book/a/$index.mp3"), png(index))
      }
      val files = File(root, "track-artwork").listFiles().orEmpty().filter { it.extension == "cover" }
      assertEquals(true, files.size <= 256)
      assertNotNull(cache.read(book, voice.core.data.ChapterId("content://book/a/279.mp3")))
    } finally {
      root.deleteRecursively()
    }
  }

  @Test
  fun `invalid image bytes are ignored`() = runTest {
    val root = createTempDirectory("track-artwork-invalid").toFile()
    try {
      val cache = TrackArtworkDiskCache(root)
      val book = voice.core.data.BookId("content://book/a")
      val chapter = voice.core.data.ChapterId("content://book/a/one.mp3")
      cache.write(book, chapter, byteArrayOf(1, 2, 3))
      assertNull(cache.read(book, chapter))
    } finally {
      root.deleteRecursively()
    }
  }

  private fun png(value: Int) = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, value.toByte(),
  )
}
