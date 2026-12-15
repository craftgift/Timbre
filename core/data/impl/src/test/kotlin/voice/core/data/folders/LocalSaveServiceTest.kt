package voice.core.data.folders

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowContentResolver
import voice.core.data.repo.internals.MemoryDataStore
import java.io.File
import java.nio.file.FileAlreadyExistsException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class LocalSaveServiceTest {
  private val context = ApplicationProvider.getApplicationContext<Application>()
  private val authority = "data.saves.documents"
  private val uri = DocumentsContract.buildTreeDocumentUri(authority, "target")
  private val grants = MemoryDataStore(emptySet<Uri>())
  private val service = LocalSaveServiceImpl(context, mockk(), grants)
  private val provider = FolderProvider().apply {
    attachInfo(this@LocalSaveServiceTest.context, ProviderInfo().apply { authority = this@LocalSaveServiceTest.authority })
    ShadowContentResolver.registerProviderInternal(this@LocalSaveServiceTest.authority, this)
  }

  @Test
  fun selectPersistsGrantAndRejectsAnExistingFileBeforeOpeningIt() = runTest {
    assertEquals("Favorites", service.select(uri))
    assertEquals(setOf(uri), grants.data.first())
    service.check(uri)
    assertFailsWith<FileAlreadyExistsException> { service.write(uri, File("song.mp3"), "audio/mpeg") }
    provider.writable = false
    assertFailsWith<SecurityException> { service.check(uri) }
  }

  @Test
  fun readOnlyFolderDoesNotBecomeASaveDestination() = runTest {
    provider.writable = false
    assertFailsWith<SecurityException> { service.select(uri) }
    assertTrue(grants.data.first().isEmpty())
  }

  private class FolderProvider : ContentProvider() {
    var writable = true
    override fun onCreate() = true

    override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
    ): Cursor {
      val children = uri.lastPathSegment == "children"
      val columns = requireNotNull(projection)
      val values = mapOf<String, Any>(
        Document.COLUMN_DISPLAY_NAME to if (children) "song.mp3" else "Favorites",
        Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR,
        Document.COLUMN_FLAGS to if (writable) Document.FLAG_DIR_SUPPORTS_CREATE else 0,
      )
      return MatrixCursor(columns).apply { addRow(columns.map(values::get)) }
    }

    override fun getType(uri: Uri) = Document.MIME_TYPE_DIR
    override fun insert(
      uri: Uri,
      values: ContentValues?,
    ): Uri = error("Unexpected create")
    override fun delete(
      uri: Uri,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = error("Unexpected delete")
    override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
    ): Int = error("Unexpected update")
  }
}
