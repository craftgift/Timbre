package voice.core.collectionSave

import android.app.Application
import android.net.Uri
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.folders.LocalSaveService
import voice.core.online.ExportedTrack
import voice.core.online.OnlineTrack
import voice.core.online.OnlineTrackExporter
import voice.core.webdav.DavSaveException
import voice.core.webdav.DavSaveService
import voice.core.webdav.WebDavExportedTrack
import voice.core.webdav.WebDavTrack
import voice.core.webdav.WebDavTrackExporter
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TrackSaverTest {
  @get:Rule val temp = TemporaryFolder()
  private val application = mockk<Application> {
    every { cacheDir } answers { temp.root }
  }
  private val exporter = mockk<OnlineTrackExporter>()
  private val track = mockk<OnlineTrack> {
    every { key } returns "track-1"
    every { title } returns "Song"
  }
  private val captured = CapturedTrack("track-1", "Song", online = track)
  private val remote = mockk<WebDavTrack> {
    every { key } returns "webdav:source:chapter"
    every { title } returns "Song"
    every { conflictsWith(any()) } returns false
  }
  private val webDavExporter = mockk<WebDavTrackExporter>()
  private val local = mockk<LocalSaveService>(relaxUnitFun = true)
  private val dav = mockk<DavSaveService>(relaxUnitFun = true)
  private val target = SaveTarget.Dav("server", "binding", "https://example.org/music/", "音乐")
  private val store = object : DataStore<SaveTarget?> {
    override val data = MutableStateFlow<SaveTarget?>(null)
    override suspend fun updateData(transform: suspend (SaveTarget?) -> SaveTarget?) = data.updateAndGet { transform(it) }
  }
  private val saver = TrackSaver(application, exporter, local, dav, store)
  private val saverWithWebDav = TrackSaver(application, exporter, local, dav, store, webDavExporter)

  private fun stage(dir: File): ExportedTrack {
    fun file(name: String) = File(dir, name).apply { writeText(name) }
    return ExportedTrack(file("song.m4a"), listOf(file("song.lrc"), file("song.jpg")), false)
  }

  @Test
  fun damagedTargetIsRecoverableButStorageErrorsPropagate() = runBlocking {
    assertFailsWith<CorruptionException> { TargetSerializer.readFrom("{".byteInputStream()) }
    val broken = object : java.io.InputStream() {
      override fun read(): Int = throw java.io.IOException("storage unavailable")
    }
    val error = assertFailsWith<java.io.IOException> { TargetSerializer.readFrom(broken) }
    assertEquals("storage unavailable", error.message)
  }

  @Test
  fun rejectedUploadReportsUnwritableAndSkipsExtras() = runBlocking {
    coEvery { exporter.prepare(track, any()) } answers { stage(secondArg()) }
    coEvery { dav.write(any(), any(), any(), any()) } throws DavSaveException(DavSaveException.Reason.WRITE_DENIED)
    assertEquals(SaveResult.UNWRITABLE, saver.save(captured, target).await())
    coVerify(exactly = 1) { dav.write(any(), any(), any(), any()) }
  }

  @Test
  fun failedFolderChangePreservesPreviousSelection() = runBlocking {
    assertEquals(null, saver.current())
    assertEquals(target, saver.select(target.folder()))
    val missing = target.folder().copy(url = "https://example.org/gone/")
    coEvery { dav.check(missing) } throws DavSaveException(DavSaveException.Reason.MISSING)
    assertFailsWith<DavSaveException> { saver.select(missing) }
    assertEquals(target, saver.current())
  }

  @Test
  fun changedAccountStopsBeforePreparingAudio() = runBlocking {
    coEvery { dav.check(any()) } throws DavSaveException(DavSaveException.Reason.CHANGED)
    assertEquals(SaveResult.CHANGED, saver.save(captured, target).await())
    coVerify(exactly = 0) { val _ = exporter.prepare(any(), any()) }
  }

  @Test
  fun audioConflictSkipsExtrasAndCleansStaging() = runBlocking {
    coEvery { exporter.prepare(track, any()) } answers { stage(secondArg()) }
    coEvery { dav.write(target.folder(), "song.m4a", any(), "audio/mp4") } throws DavSaveException(DavSaveException.Reason.CONFLICT)
    assertEquals(SaveResult.CONFLICT, saver.save(captured, target).await())
    coVerify(exactly = 1) { dav.write(any(), any(), any(), any()) }
    assertTrue(File(temp.root, "collection").list()!!.isEmpty())
  }

  @Test
  fun failedLyricsStillPublishCoverAndAllowAnotherSave() = runBlocking {
    coEvery { exporter.prepare(track, any()) } answers { stage(secondArg()) }
    coEvery { dav.write(any(), "song.lrc", any(), any()) } throws DavSaveException(DavSaveException.Reason.NETWORK)
    assertEquals(SaveResult.PARTIAL, saver.save(captured, target).await())
    coVerify(exactly = 1) { dav.write(target.folder(), "song.jpg", any(), "image/jpeg") }
    coEvery { exporter.prepare(track, any()) } throws CancellationException()
    assertFailsWith<CancellationException> { saver.save(captured, target).await() }
    assertTrue(File(temp.root, "collection").list()!!.isEmpty())
  }

  @Test
  fun webDavCaptureUsesTheCurrentChapterAndPreservesOriginalAudioBytes() = runBlocking {
    coEvery { exporter.capture(any(), any()) } returns null
    coEvery { webDavExporter.capture(BookId("https://source.example/music"), ChapterId("https://source.example/music/Song.mp3")) } returns
      remote
    val captured =
      checkNotNull(saverWithWebDav.capture(BookId("https://source.example/music"), ChapterId("https://source.example/music/Song.mp3")))
    assertEquals("webdav:source:chapter", captured.key)
    val original = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0, 0, 0, 0, 4, 0, 0, 0, 0, -1, -5, -112, 0)
    coEvery { webDavExporter.prepare(remote, any()) } answers {
      val directory = secondArg<File>()
      val stagedAudio = File(directory, "Song.MP3").apply { writeBytes(original) }
      val lyrics = File(directory, "Song.LRC").apply { writeText("[00:01.00]line") }
      mockk<WebDavExportedTrack> {
        every { audio } returns stagedAudio
        every { extras } returns listOf(lyrics)
        every { partial } returns false
      }
    }
    val written = mutableMapOf<String, ByteArray>()
    coEvery { dav.write(any(), any(), any(), any()) } coAnswers {
      written[secondArg()] = thirdArg<File>().readBytes()
    }

    assertEquals(SaveResult.SAVED, saverWithWebDav.save(captured, target).await())
    assertEquals(setOf("Song.MP3", "Song.LRC"), written.keys)
    assertTrue(original.contentEquals(written.getValue("Song.MP3")), "WebDAV audio must be published byte-for-byte")
    coVerify(exactly = 1) { dav.write(target.folder(), "Song.MP3", any(), "audio/mpeg") }
    coVerify(exactly = 1) { dav.write(target.folder(), "Song.LRC", any(), "application/octet-stream") }
  }

  @Test
  fun unsupportedSourceIsDistinctFromUnsupportedDestination() = runBlocking {
    val captured = CapturedTrack(remote.key, remote.title, webDav = remote)
    coEvery { webDavExporter.prepare(remote, any()) } throws DavSaveException(DavSaveException.Reason.UNSUPPORTED)
    assertEquals(SaveResult.UNSUPPORTED, saverWithWebDav.save(captured, target).await())
    coEvery { dav.check(any()) } throws DavSaveException(DavSaveException.Reason.UNSUPPORTED)
    assertEquals(SaveResult.UNWRITABLE, saverWithWebDav.save(captured, target).await())
    coVerify(exactly = 0) { dav.write(any(), any(), any(), any()) }
  }

  @Test
  fun webDavSameSourceDestinationIsRejectedBeforeAnyDestinationRequest() = runBlocking {
    every { remote.conflictsWith(target.folder()) } returns true
    val captured = CapturedTrack(remote.key, remote.title, webDav = remote)

    assertEquals(SaveResult.CONFLICT, saverWithWebDav.save(captured, target).await())
    coVerify(exactly = 0) { dav.check(any()) }
    coVerify(exactly = 0) { dav.write(any(), any(), any(), any()) }
    coVerify(exactly = 0) { val _ = webDavExporter.prepare(any(), any()) }
  }

  @Test
  fun localGrantHeldUntilTransferCompletesAfterChangingFolder() = runBlocking {
    mockkStatic(Uri::class)
    val resume = CompletableDeferred<Unit>()
    try {
      val uri = mockk<Uri>()
      val tree = uri.toString()
      every { Uri.parse(tree) } returns uri
      coEvery { local.select(uri) } returns "Music"
      val selected = saver.select(uri)
      val preparing = CompletableDeferred<Unit>()
      coEvery { exporter.prepare(track, any()) } coAnswers {
        preparing.complete(Unit)
        resume.await()
        stage(secondArg())
      }
      val job = saver.save(captured, selected)
      withTimeout(10_000) {
        preparing.await()
        assertEquals(SaveResult.RUNNING, saver.save(captured, selected).await())
        assertEquals(target, saver.select(target.folder()))
        coVerify(exactly = 0) { local.release(any()) }
        resume.complete(Unit)
        assertEquals(SaveResult.SAVED, job.await())
        coVerify(exactly = 3) { local.write(uri, any(), any()) }
        coVerify(exactly = 1) { local.release(uri) }
        coVerify(exactly = 0) { dav.write(any(), any(), any(), any()) }
      }
    } finally {
      resume.complete(Unit)
      unmockkStatic(Uri::class)
    }
  }
}
