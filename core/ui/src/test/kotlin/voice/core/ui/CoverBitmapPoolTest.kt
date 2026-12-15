package voice.core.ui

import android.graphics.Bitmap
import io.mockk.every
import io.mockk.mockk
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class CoverBitmapPoolTest {
  @Test
  fun `fingerprints sizes and revisions follow exact entries through eviction`() {
    val copy = mockk<Bitmap> { every { byteCount } returns 128 }
    val source = mockk<Bitmap> {
      every { config } returns Bitmap.Config.ARGB_8888
      every { copy(any(), false) } returns copy
    }
    val uri = "test/song"
    with(CoverBitmapPool) {
      put("$uri@other", 100, source)
      assertNull(getAny(uri))
      put(uri, 100, source, "a")
      assertSame(copy, getMatching(uri, 100, "a"))
      assertNull(getMatching(uri, 100, "b"))
      put(uri, 200, source, "b")
      val before = revision(uri)
      repeat(63) { put("test/$it", 100, source) }
      assertNull(get(uri, 100))
      assertNotEquals(before, revision(uri))
      assertSame(copy, getMatching(uri, 200, "b"))
      repeat(64) { put("test/$it", 100, source) }
      assertEquals(0, revision(uri))
      put(uri, 100, source)
      put(uri, 200, source)
      remove(uri)
      assertNull(getAny(uri))
      assertEquals(0, revision(uri))
      repeat(64) { remove("test/$it") }
    }
  }
}
