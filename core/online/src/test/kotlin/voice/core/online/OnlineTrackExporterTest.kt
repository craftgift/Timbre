package voice.core.online

import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import voice.core.data.BookId
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OnlineTrackExporterTest {
  @get:Rule val temp = TemporaryFolder()
  private val ref = OnlineChapterRef("jdr:test", "album", "one")
  private val catalog = mockk<OnlinePlaybackCatalog>()
  private val service = mockk<OnlineSourceService>()
  private val cache by lazy { OnlineChapterFileCache(temp.newFolder()) }
  private val exporter by lazy {
    OnlineTrackExporter(catalog, service, cache, OkHttpClient(), OnlineRegressionStore(""), OnlineRegressionStore(""))
  }

  @Test
  fun filenamesStayInTheSelectedDirectoryAndPreserveUnicode() {
    assertEquals("Track", trackFileStem("", ".."))
    assertEquals("_CON", trackFileStem("", "CON"))
    assertEquals("🎵星光_夜", trackFileStem("", "🎵星光/夜"))
    assertEquals("字".repeat(79), trackFileStem("", "字".repeat(79) + "🎵"))
  }

  @Test
  fun captureRetainsOriginalChapterAndCopiesCachedAudioWithoutResolvingAgain() = runBlocking {
    val original = OnlineChapter("one", "A/B", order = 41, artist = "Singer")
    coEvery { catalog.chapterFor(ref) } returns original
    every { service.captureTrack(ref, 41) } returns OnlineTrackSource(
      audio = { error("already cached") },
      subtitles = { listOf(OnlineSubtitleCue(61239, 63000, "line")) },
    )
    val key = OnlineUri.build(ref.source, ref.bookId, ref.chapterId)
    assertNull(exporter.capture(BookId(OnlineUri.buildBookUri(ref.source, "other")), key))
    val track = assertNotNull(exporter.capture(BookId(OnlineUri.buildBookUri(ref.source, ref.bookId)), key))
    coEvery { catalog.chapterFor(ref) } returns null
    val cached = cache.fileFor(ref)
    cached.parentFile!!.mkdirs()
    cached.writeText("fLaCcached")
    val result = exporter.prepare(track, temp.newFolder())
    assertEquals(key, track.key)
    assertEquals("Singer - A_B.flac", result.audio.name)
    assertEquals("fLaCcached", result.audio.readText())
    assertEquals("fLaCcached", cached.readText())
    assertEquals("Singer - A_B.lrc", result.extras.single().name)
    assertEquals("[01:01.23]line\n", result.extras.single().readText())
    assertFalse(result.partial)
  }

  @Test
  fun exportPreservesPlaybackTempAndDoesNotForwardStreamHeadersToCover() = runBlocking {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(MockResponse.Builder().body("0000ftypM4A data").build())
      server.enqueue(MockResponse.Builder().body("RIFF0000WEBPdata").build())
      val tmp = cache.tmpFileFor(ref)
      tmp.parentFile!!.mkdirs()
      tmp.writeText("prefetch")
      val chapter = OnlineChapter("one", "Song", cover = server.url("/cover").toString())
      val source = OnlineTrackSource(
        audio = { ResolvedStream(server.url("/song.mp3").toString(), mapOf("Referer" to "test")) },
        subtitles = { throw IOException() },
      )
      val result = exporter.prepare(OnlineTrack(ref, chapter, source), temp.newFolder())
      assertEquals("Song.m4a", result.audio.name)
      assertEquals("Song.webp", result.extras.single().name)
      assertTrue(result.partial)
      assertEquals("test", server.takeRequest().headers["Referer"])
      assertNull(server.takeRequest().headers["Referer"])
      assertEquals("prefetch", tmp.readText())
      assertFalse(cache.isCached(ref))
    }
  }

  @Test
  fun id3RequiresAnAudioFrameAndPreservesItsFormat() {
    val file = temp.newFile()
    val tag = byteArrayOf(73, 68, 51, 4, 0, 0, 0, 0, 0, 2, 0, 0)
    val mp3 = byteArrayOf(-1, -5, -112, 0) + ByteArray(413)
    val aac = byteArrayOf(-1, -15, 80, -128, 1, 31, -4, 0)
    file.writeBytes(tag + mp3)
    assertEquals("mp3", audioExtension(file))
    file.writeBytes(tag + aac)
    assertEquals("aac", audioExtension(file))
    for (bytes in listOf(tag, tag.copyOf(8), tag + mp3.copyOf(416), tag + aac.copyOf(7))) {
      file.writeBytes(bytes)
      assertNull(audioExtension(file))
    }
  }

  @Test
  fun cacheAndExportRequireTheCompleteRangeAndActualTotal() = runBlocking {
    MockWebServer().use { server ->
      server.start()
      val downloader = OnlineChapterDownloader(OkHttpClient(), OnlineRegressionStore(""), OnlineRegressionStore(""), cache)
      val stream = ResolvedStream(server.url("/song").toString())
      fun enqueue(range: String) {
        server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Range", range).body("fLaCdata").build())
      }
      for (range in listOf("bytes 0-7/16", "bytes 8-15/16", "bytes 0-7/*", "bytes 0-15/16")) {
        enqueue(range)
        val result = downloader.download(ref, stream, { true }) { _, _ -> }
        assertTrue(result is DownloadOutcome.Failed)
        assertFalse(cache.isCached(ref))
        assertFalse(cache.tmpFileFor(ref).exists())
      }
      enqueue("bytes 0-7/8")
      assertEquals(DownloadOutcome.Stored, downloader.download(ref, stream, { true }) { _, _ -> })
      assertEquals("fLaCdata", cache.fileFor(ref).readText())
      enqueue("bytes 0-7/8")
      val output = temp.newFile()
      assertEquals(DownloadOutcome.Stored, downloader.export(ref, stream, output))
      assertEquals("fLaCdata", output.readText())
    }
  }

  @Test
  fun evictionWhileOpeningCacheFallsBackToSourceAndPreservesNetworkFailure() = runBlocking {
    val missing = object : File(temp.root, "evicted") {
      override fun length(): Long = 42L
    }
    val evicted = mockk<OnlineChapterFileCache>()
    every { evicted.fileFor(ref) } returns missing
    val client = OkHttpClient.Builder().addInterceptor { throw SocketTimeoutException() }.build()
    val subject = OnlineTrackExporter(catalog, service, evicted, client, OnlineRegressionStore(""), OnlineRegressionStore(""))
    val source = OnlineTrackSource({ ResolvedStream("https://example.org/audio") }, { emptyList() })
    val dir = temp.newFolder()
    assertFailsWith<SocketTimeoutException> { subject.prepare(OnlineTrack(ref, OnlineChapter("one", "Song"), source), dir) }
    assertTrue(dir.listFiles()!!.isEmpty())
  }

  @Test
  fun rejectsErrorPageAndPartialResponseWithoutPublishingAudio() = runBlocking {
    MockWebServer().use { server ->
      server.start()
      server.enqueue(MockResponse.Builder().body("<html>not audio").build())
      server.enqueue(MockResponse.Builder().code(206).body("ID3partial").build())
      val source = OnlineTrackSource({ ResolvedStream(server.url("/audio").toString()) }, { emptyList() })
      val track = OnlineTrack(ref, OnlineChapter("one", "Song"), source)
      repeat(2) {
        val dir = temp.newFolder()
        assertFailsWith<IOException> { exporter.prepare(track, dir) }
        assertTrue(dir.listFiles()!!.isEmpty())
      }
    }
  }
}
