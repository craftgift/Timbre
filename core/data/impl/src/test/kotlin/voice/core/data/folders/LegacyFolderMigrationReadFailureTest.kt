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
import voice.core.documentfile.DelegatingCachedDocumentFileFactory
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class LegacyFolderMigrationReadFailureTest {
  @Test
  fun rootNullChildCursorKeepsLegacyRegistrationAndRetriesThroughTheRealAdapter() = runTest {
    verifyFailedReadIsRetained(FolderType.Root, returnNullCursor = true)
  }

  @Test
  fun authorNestedReadFailureKeepsLegacyRegistrationAndRetriesThroughTheRealAdapter() = runTest {
    verifyFailedReadIsRetained(FolderType.Author, returnNullCursor = false)
  }

  private suspend fun verifyFailedReadIsRetained(
    type: FolderType,
    returnNullCursor: Boolean,
  ) {
    val context = ApplicationProvider.getApplicationContext<Application>()
    val provider = MigrationProvider(type, returnNullCursor)
    provider.attachInfo(context, ProviderInfo().apply { authority = AUTHORITY })
    ShadowContentResolver.registerProviderInternal(AUTHORITY, provider)
    val uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "library")
    val existing = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "existing")
    val root = MemoryDataStore(if (type == FolderType.Root) setOf(uri) else emptySet())
    val author = MemoryDataStore(if (type == FolderType.Author) setOf(uri) else emptySet())
    val singleFolders = MemoryDataStore(setOf(existing))
    val singleFiles = MemoryDataStore(emptySet<Uri>())
    val done = MemoryDataStore(false)
    val folders = AudiobookFoldersImpl(
      rootAudioBookFoldersStore = root,
      singleFolderAudiobookFoldersStore = singleFolders,
      singleFileAudiobookFoldersStore = singleFiles,
      authorAudiobookFoldersStore = author,
      bookshelfMigrationDoneStore = done,
      saveGrants = MemoryDataStore(emptySet()),
      context = context,
      cachedDocumentFileFactory = DelegatingCachedDocumentFileFactory(context, emptySet()),
      analytics = mockk(relaxed = true),
      persistedUriPermissions = object : PersistedUriPermissions {
        override fun persistedUris() = setOf(uri, existing)
      },
      remoteBookSources = mockk(relaxed = true),
    )

    folders.migrateLegacyFolders()

    assertTrue(provider.failedQueries > 0, "the real adapter must reach the failing provider query")
    assertFalse(done.data.first(), "a failed enumeration must leave migration pending")
    assertEquals(setOf(uri), if (type == FolderType.Root) root.data.first() else author.data.first())
    assertEquals(setOf(existing), singleFolders.data.first())
    assertTrue(singleFiles.data.first().isEmpty())

    provider.failReads = false
    folders.migrateLegacyFolders()

    val bookId = if (type == FolderType.Root) "library/Book" else "library/Author/Book"
    val expected = DocumentsContract.buildDocumentUriUsingTree(uri, bookId)
    assertTrue(done.data.first(), "the unchanged registration must be retried after the provider recovers")
    assertTrue(root.data.first().isEmpty())
    assertTrue(author.data.first().isEmpty())
    assertEquals(setOf(existing, expected), singleFolders.data.first())
    assertTrue(singleFiles.data.first().isEmpty())
  }

  class MigrationProvider(
    private val type: FolderType,
    private val returnNullCursor: Boolean,
  ) : ContentProvider() {
    var failReads = true
    var failedQueries = 0

    override fun onCreate() = true

    override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
    ): Cursor? {
      val id = DocumentsContract.getDocumentId(uri)
      val children = uri.lastPathSegment == "children"
      val failureParent = if (type == FolderType.Root) "library" else "library/Author"
      if (children && id == failureParent && failReads) {
        failedQueries++
        if (returnNullCursor) return null
        throw IOException("Legacy directory unavailable")
      }
      val childId = when {
        !children -> id
        id == "library" && type == FolderType.Author -> "library/Author"
        id == "library" -> "library/Book"
        id == "library/Author" -> "library/Author/Book"
        else -> null
      }
      val columns = requireNotNull(projection)
      return MatrixCursor(columns).apply {
        if (childId != null) {
          val values = mapOf<String, Any>(
            Document.COLUMN_DOCUMENT_ID to childId,
            Document.COLUMN_MIME_TYPE to Document.MIME_TYPE_DIR,
            Document.COLUMN_DISPLAY_NAME to childId.substringAfterLast('/'),
            Document.COLUMN_SIZE to 0L,
            Document.COLUMN_LAST_MODIFIED to 1_000L,
          )
          addRow(columns.map(values::get))
        }
      }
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
    private const val AUTHORITY = "data.migration.read.failure"
  }
}
