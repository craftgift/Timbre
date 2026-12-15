package voice.core.scanner

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowContentResolver
import voice.core.common.PlaybackIoGate
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.folders.AudiobookFolders
import voice.core.data.folders.AudiobookFoldersImpl
import voice.core.data.folders.FolderType
import voice.core.data.folders.PersistedUriPermissions
import voice.core.data.folders.RemoteBookSources
import voice.core.data.repo.BookContentRepoImpl
import voice.core.data.repo.BookRepositoryImpl
import voice.core.data.repo.ChapterRepoImpl
import voice.core.data.repo.internals.AppDb
import voice.core.documentfile.DelegatingCachedDocumentFileFactory
import voice.core.webdav.MemoryDataStore
import voice.core.webdav.WebDavLibrary
import java.lang.reflect.Proxy
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class ScannerRegistrationRegressionTest {
  @Test
  fun SCN04_partialLostPermissionCannotDeactivateAStillRegisteredBook() = runBlocking {
    withTimeout(20_000) {
      val context = ApplicationProvider.getApplicationContext<android.app.Application>()
      val provider = RegistrationProvider()
      provider.attachInfo(context, ProviderInfo().apply { authority = AUTHORITY })
      ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
      val a = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "A")
      val b = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "B")
      val registrations = MemoryDataStore(setOf(a, b))
      val remote = object : RemoteBookSources {
        override fun books() = flowOf(emptyList<voice.core.data.folders.DocumentFileWithUri>())
        override suspend fun hasAnyBooks() = false
        override suspend fun removeBookRegistration(bookId: BookId) = false
      }
      val factory = DelegatingCachedDocumentFileFactory(context, emptySet())
      val permissions = object : PersistedUriPermissions {
        override fun persistedUris() = setOf(b)
      }
      val constructor = AudiobookFoldersImpl::class.java.declaredConstructors.single { it.parameterCount == 11 }
      val analyticsType = constructor.parameterTypes[8]
      val analytics = Proxy.newProxyInstance(analyticsType.classLoader, arrayOf(analyticsType)) { _, _, _ -> null }
      val folders = constructor.newInstance(
        MemoryDataStore(emptySet<Uri>()), registrations, MemoryDataStore(emptySet<Uri>()),
        MemoryDataStore(emptySet<Uri>()), MemoryDataStore(true), MemoryDataStore(emptySet<Uri>()),
        context, factory, analytics, permissions, remote,
      ) as AudiobookFolders
      assertTrue(folders.hasAnyFolders())
      assertEquals(setOf(b), folders.all().first()[FolderType.SingleFolder]!!.map { it.uri }.toSet())
      val db = Room.inMemoryDatabaseBuilder(context, AppDb::class.java).allowMainThreadQueries().build()
      try {
        val contents = BookContentRepoImpl(db.bookContentDao())
        val chapters = ChapterRepoImpl(db.chapterDao())
        val books = BookRepositoryImpl(chapters, contents)
        val ids = listOf(a, b).map { DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)) }
        ids.forEach { documentUri ->
          val bookId = BookId(documentUri)
          val chapter =
            ChapterId(DocumentsContract.buildDocumentUriUsingTree(documentUri, "${DocumentsContract.getDocumentId(documentUri)}/1"))
          chapters.put(Chapter(chapter, "Chapter 1", 100_000, Instant.ofEpochMilli(1_000), 100, emptyList()))
          contents.put(
            BookContent(
              id = bookId, playbackSpeed = 1F, skipSilence = false, isActive = true, lastPlayedAt = Instant.EPOCH,
              author = null, name = "Book", addedAt = Instant.EPOCH, chapters = listOf(chapter), currentChapter = chapter,
              positionInChapter = 42_000, cover = null, gain = 0F, genre = null, narrator = null, series = null, part = null,
            ),
          )
        }
        val progress = ScanProgressReporter()
        val analyzer = mockk<MediaAnalyzer>(relaxed = true)
        val scanner = MediaScanner(
          contents,
          ChapterParser(chapters, analyzer, progress, PlaybackIoGate()),
          BookParser(contents, analyzer, factory),
          mockk(),
          progress,
          PlaybackIoGate(),
        )
        val library = mockk<WebDavLibrary> {
          coEvery { withStableLibrary<Unit>(any()) } coAnswers {
            firstArg<suspend () -> Unit>().invoke()
          }
        }
        val trigger = MediaScanTrigger(
          audiobookFolders = folders,
          remoteBookSources = remote,
          scanner = scanner,
          coverScanner = mockk(relaxed = true),
          bookRepo = books,
          scanProgressReporter = progress,
          analysisParallelismStore = MemoryDataStore(1),
          analysisSemaphore = Semaphore(7),
          webDavLibrary = library,
        )
        suspend fun scanAndAwait() {
          trigger.scan(restartIfScanning = true)
          val field = MediaScanTrigger::class.java.getDeclaredField("scanningJob").apply { isAccessible = true }
          (field.get(trigger) as kotlinx.coroutines.Job).join()
        }
        scanAndAwait()
        val aId = BookId(ids[0])
        val bId = BookId(ids[1])
        assertTrue(provider.bChildQueries > 0, "B must remain readable through the real adapter")
        assertTrue(contents.get(aId)!!.isActive, "SCN-04: missing grant is not removal of A's registration")
        assertEquals(42_000, contents.get(aId)!!.positionInChapter)
        assertTrue(contents.get(bId)!!.isActive)

        registrations.updateData { it - a }
        scanAndAwait()

        assertFalse(contents.get(aId)!!.isActive, "a genuinely removed registration may be deactivated after a complete scan")
        assertTrue(contents.get(bId)!!.isActive)
      } finally {
        db.close()
      }
    }
  }

  class RegistrationProvider : ContentProvider() {
    var bChildQueries = 0
    override fun onCreate() = true
    override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
    ): Cursor {
      val children = uri.lastPathSegment == "children"
      val parent = DocumentsContract.getDocumentId(uri)
      if (children && parent == "B") bChildQueries++
      val id = if (children) "$parent/1" else parent
      val directory = !children && !id.contains('/')
      val columns = projection!!.map { it }
      val values = mapOf<String, Any>(
        Document.COLUMN_DOCUMENT_ID to id,
        Document.COLUMN_MIME_TYPE to if (directory) Document.MIME_TYPE_DIR else "audio/mpeg",
        Document.COLUMN_DISPLAY_NAME to if (directory) "Book $id" else "Chapter 1.mp3",
        Document.COLUMN_SIZE to if (directory) 0L else 100L,
        Document.COLUMN_LAST_MODIFIED to 1_000L,
      )
      return MatrixCursor(columns.toTypedArray()).apply { addRow(columns.map(values::get)) }
    }
    override fun getType(uri: Uri) = Document.MIME_TYPE_DIR
    override fun insert(
      uri: Uri,
      values: ContentValues?,
    ): Uri? = throw UnsupportedOperationException()
    override fun delete(
      uri: Uri,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()
    override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException()
  }

  companion object {
    private const val AUTHORITY = "scanner.registration.regression"
  }
}
