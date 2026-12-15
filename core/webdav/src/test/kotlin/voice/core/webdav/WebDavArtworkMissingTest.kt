package voice.core.webdav

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Test
import voice.core.data.TrackSidecarIndex
import voice.core.data.TrackSidecars
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebDavArtworkMissingTest {
  private val url = "https://nas.example/music/song.mp3".toHttpUrl()
  private val song = WebDavResource(url.toString(), "song.mp3", false, 100L, 1L)
  private val picture = WebDavResource("https://nas.example/music/song.jpg", "song.jpg", false, 100L, 1L)

  private fun missing(
    header: ByteArray?,
    files: List<WebDavResource>? = listOf(song),
  ): Boolean = TrackSidecars(mp3Header = header).confirmArtworkMissing(
    url,
    files,
    files?.let {
      TrackSidecarIndex(it) { file -> file.name }
    },
  ).artworkMissing

  @Test
  fun `only complete tags and a successful listing can remove artwork`() {
    val header = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, 11)
    val size = byteArrayOf(0, 0, 0, 1, 0, 0, 1)
    val plain = header + "TIT2".encodeToByteArray() + size
    assertTrue(missing(plain))
    assertTrue(missing(plain.copyOf().apply { this[3] = 4 }))
    assertFalse(missing(header + "APIC".encodeToByteArray() + size))
    assertFalse(missing(header))
    assertFalse(missing(null))
    assertFalse(missing(plain, null))
    assertFalse(missing(plain, emptyList()))
    assertFalse(missing(plain, listOf(song, picture)))
    assertFalse(missing(plain.copyOf().apply { this[5] = 1 }))
  }
}
