package voice.core.webdav

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.backup.BackupBookSelection
import voice.core.data.backup.BookImportState
import voice.core.data.backup.ShelfBackupBook
import voice.core.data.backup.ShelfBackupContribution
import voice.core.data.backup.ShelfBackupContributor
import voice.core.data.backup.ShelfBackupKind
import voice.core.data.backup.ShelfBackupRestore
import voice.core.data.backup.ShelfBackupRestoredBook
import voice.core.data.repo.BookRepository
import voice.core.data.repo.ChapterRepo
import java.io.IOException
import java.net.URI
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavBackupServiceTest {

  private lateinit var server: MockWebServer
  private lateinit var service: WebDavBackupService
  private lateinit var target: MemoryDataStore<WebDavBackupTarget>
  private lateinit var servers: MemoryDataStore<List<WebDavServer>>
  private lateinit var config: WebDavServer
  private lateinit var resolver: WebDavCredentialResolver
  private val repository = mockk<BookRepository>()
  private val restoredContents = mutableListOf<BookContent>()
  private val chapterRepo = mockk<ChapterRepo>()
  private val imports = mockk<BookImportState>()
  private val first = book("first", 1_234L)
  private val second = book("second", 5_678L)
  private val bookmarks = SelectionContributor("bookmarks", listOf("first", "second"))
  private val online = SelectionContributor("online", listOf("online://book/A/1", "online://book/A/2"), true)
  private val settings = SelectionContributor("settings", listOf("theme"), kind = ShelfBackupKind.Settings)
  private val files = ConcurrentHashMap<String, String>()
  private val requests = CopyOnWriteArrayList<RecordedRequest>()
  private var writeStatus = 201
  private var moveStatus = 201
  private var readStatus = 200
  private var entityTag: String? = "\"revision-1\""
  private var beforeMove: (() -> Unit)? = null
  private var afterStaging: (() -> Unit)? = null
  private var afterRead: (() -> Unit)? = null

  @Before
  fun setUp() {
    server = MockWebServer()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val path = checkNotNull(request.url).encodedPath
        return when (request.method) {
          "GET" -> if (readStatus != 200) {
            response(readStatus)
          } else {
            files[path]?.let { contents ->
              afterRead?.invoke()
              val result = MockResponse.Builder().code(200).body(contents)
              entityTag?.let { val _ = result.setHeader("ETag", it) }
              result.build()
            } ?: response(404)
          }
          "PUT" -> {
            if (writeStatus in 200..299) files[path] = request.body?.utf8().orEmpty()
            afterStaging?.invoke()
            response(writeStatus)
          }
          "MOVE" -> {
            beforeMove?.invoke()
            if (moveStatus in 200..299) {
              val destinationUrl = checkNotNull(request.headers["Destination"])
              val destination = URI(destinationUrl).rawPath
              if (request.headers["Overwrite"] == "F" && files.containsKey(destination)) return response(412)
              val condition = request.headers["If"]
              if (condition != null && (!files.containsKey(destination) || condition != "<$destinationUrl> ([$entityTag])")) {
                return response(412)
              }
              val contents = files.remove(path) ?: return response(404)
              files[destination] = contents
            }
            response(moveStatus)
          }
          "DELETE" -> {
            files.remove(path)
            response(204)
          }
          else -> response(405)
        }
      }
    }
    server.start()
    config = WebDavServer("nas", "Library", server.url("/dav").toString(), "user", "")
    resolver = mockk<WebDavCredentialResolver>()
    every { resolver.byId(config.id) } returns WebDavCredentialResolver.Resolved(config, "secret")
    servers = MemoryDataStore(listOf(config))
    target = MemoryDataStore(WebDavBackupTarget(config.id, server.url("/dav/backups").toString(), deviceId = "this-install"))
    coEvery { repository.all() } returns listOf(first, second)
    coEvery { repository.incompleteCount() } returns 0
    every { imports.chapterTotals() } returns emptyMap()
    coEvery { repository.updatePlaybackPosition(any(), any(), any(), any()) } returns Unit
    coEvery { repository.restoreBook(any(), any()) } coAnswers {
      val id = firstArg<BookId>()
      val update = secondArg<(BookContent) -> BookContent>()
      restoredContents += update(repository.all().single { it.id == id }.content)
    }
    service = WebDavBackupService(
      WebDavClient(),
      resolver,
      repository,
      chapterRepo,
      imports,
      servers,
      target,
      linkedSetOf(bookmarks, online, settings),
      emptySet(),
      emptySet(),
      emptySet(),
    )
  }

  @After
  fun tearDown() {
    server.close()
  }

  @Test
  fun `changing a server address under the same id invalidates its old backup folder`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val changed = config.copy(baseUrl = "https://new-server.invalid/dav", username = "new-user")
    val _ = servers.updateData { listOf(changed) }
    every { resolver.byId(config.id) } returns WebDavCredentialResolver.Resolved(changed, "new-secret")

    assertEquals(null, service.currentLocation())
    assertEquals(null, service.location().first())
    assertNoFolderWithoutRequests(draft)
  }

  @Test
  fun `a changed server base path requires a newly selected backup folder`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val changed = config.copy(baseUrl = server.url("/new-dav").toString())
    val _ = servers.updateData { listOf(changed) }
    every { resolver.byId(config.id) } returns WebDavCredentialResolver.Resolved(changed, "new-secret")

    assertEquals(null, service.currentLocation())
    assertNoFolderWithoutRequests(draft)

    val folder = server.url("/new-dav/backups").toString()
    service.setLocation(changed.id, folder)
    assertEquals(folder, service.currentLocation()?.folderUrl)
    assertEquals(WebDavBackupTargetStatus.Ready, service.targetStatus())
    assertIs<WebDavBackupResult.Success>(service.backup())
    assertEquals(listOf("PUT", "MOVE"), requests.map { it.method })
    assertTrue(files.containsKey("/new-dav/backups/${WebDavBackup.FILE_NAME}"))
  }

  @Test
  fun `folders on another origin or outside the server base never receive backup requests`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val other = MockWebServer()
    other.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse = response(403)
    }
    other.start()
    try {
      val folders = listOf(
        other.url("/dav/backups").toString(),
        server.url("/outside/backups").toString(),
        server.url("/dav-private/backups").toString(),
      )
      for (folder in folders) {
        service.setLocation(config.id, folder)

        assertEquals(null, service.currentLocation())
        assertEquals(null, service.location().first())
        assertNoFolderWithoutRequests(draft)
        assertEquals(0, other.requestCount)
      }
    } finally {
      other.close()
    }
  }

  @Test
  fun `configured backup folders with encoded path traversal never receive requests`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val origin = server.url("/").toString().trimEnd('/')
    val folders = listOf(
      "$origin/dav/../outside",
      "$origin/dav/%2e%2e/outside",
      "$origin/dav/%252e%252e/outside",
      "$origin/dav/%2e%2e%2foutside",
    )

    for (folder in folders) {
      target.updateData { it.copy(folderUrl = folder) }

      assertEquals(null, service.currentLocation())
      assertNoFolderWithoutRequests(draft)
    }
  }

  @Test
  fun `resolved credentials must also belong to the selected backup folder`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val staleServers = listOf(
      config.copy(baseUrl = "https://old-server.invalid/dav"),
      config.copy(baseUrl = server.url("/other-base").toString()),
    )
    for (stale in staleServers) {
      every { resolver.byId(config.id) } returns WebDavCredentialResolver.Resolved(stale, "stale-secret")

      assertNoFolderWithoutRequests(draft)
    }
  }

  private suspend fun assertNoFolderWithoutRequests(draft: WebDavBackupDraft) {
    assertEquals(WebDavBackupTargetStatus.NoFolder, service.targetStatus())
    assertIs<WebDavBackupResult.NoFolder>(service.backup())
    assertIs<WebDavBackupResult.NoFolder>(service.upload(draft, null, protectForeign = true))
    assertIs<WebDavBackupResult.NoFolder>(service.upload(draft, null))
    assertIs<WebDavBackupReadResult.NoFolder>(service.read())
    assertIs<WebDavBackupListResult.NoFolder>(service.backups())
    assertIs<WebDavRestoreResult.NoFolder>(service.restore())
    assertTrue(requests.isEmpty())
    assertTrue(files.isEmpty())
  }

  @Test
  fun `bound manual backup refuses a changed destination before preparing content`() = runTest {
    val expected = checkNotNull(service.currentLocation())
    service.setLocation(config.id, server.url("/dav/other").toString())

    val result = service.backup(null, WebDavBackupScope.Everything, expected, overwriteConfirmed = false)

    assertIs<WebDavBackupResult.Failure>(result)
    assertTrue(requests.isEmpty())
  }

  @Test
  fun `unconfirmed manual backup refuses a file created after the listing`() = runTest {
    files[backupPath] = "someone else's backup"
    val expected = checkNotNull(service.currentLocation())

    val result = service.backup(null, WebDavBackupScope.Everything, expected, overwriteConfirmed = false)

    assertIs<WebDavBackupResult.Failure>(result)
    assertEquals("someone else's backup", files[backupPath])
    assertEquals("F", requests.single { it.method == "MOVE" }.headers["Overwrite"])
    assertTrue(requests.any { it.method == "DELETE" })
  }

  @Test
  fun `confirmed manual backup can replace the selected file`() = runTest {
    files[backupPath] = "old backup"
    val expected = checkNotNull(service.currentLocation())

    val result = service.backup(null, WebDavBackupScope.Everything, expected, overwriteConfirmed = true)

    assertIs<WebDavBackupResult.Success>(result)
    assertEquals("T", requests.single { it.method == "MOVE" }.headers["Overwrite"])
    assertTrue(uploaded().books.isNotEmpty())
  }

  @Test
  fun `readFile preserves a safe legacy filename with percent and colon`() = runTest {
    val fileName = ".timbre-backup-legacy%raw:chapter.json"
    val path = "${server.url("/dav/backups").encodedPath}/${android.net.Uri.encode(fileName)}"
    files[path] = """{"version":3,"createdAt":"2026-01-01T00:00:00Z","books":[],"extras":{}}"""
    val expected = checkNotNull(service.currentLocation())

    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.readFile(fileName, expected)).snapshot

    assertEquals("legacy%raw:chapter", snapshot.label)
    assertEquals(expected, snapshot.sourceLocation)
    assertEquals(path, requests.single { it.method == "GET" }.url.encodedPath)
  }

  @Test
  fun `readFile rejects unsafe or non-backup file names before network access`() = runTest {
    val expected = checkNotNull(service.currentLocation())

    for (name in listOf(".timbre-backup-%2foutside.json", ".timbre-backup-../outside.json", "ordinary.json")) {
      assertIs<WebDavBackupReadResult.Failure>(service.readFile(name, expected))
    }

    assertTrue(requests.isEmpty())
  }

  @Test
  fun `readFile rejects a destination changed during download`() = runTest {
    val fileName = ".timbre-backup-legacy%raw:chapter.json"
    val path = "${server.url("/dav/backups").encodedPath}/${android.net.Uri.encode(fileName)}"
    files[path] = """{"version":3,"createdAt":"2026-01-01T00:00:00Z","books":[],"extras":{}}"""
    val expected = checkNotNull(service.currentLocation())
    afterRead = {
      kotlinx.coroutines.runBlocking {
        target.updateData { it.copy(folderUrl = server.url("/dav/other").toString()) }
      }
    }

    val result = service.readFile(fileName, expected)

    assertIs<WebDavBackupReadResult.Failure>(result)
    assertEquals(listOf("GET"), requests.map { it.method })
  }

  @Test
  fun `all books backup includes local online bookmarks and settings`() = runTest {
    val result = assertIs<WebDavBackupResult.Success>(service.backup())
    val payload = uploaded()

    assertEquals(4, result.bookCount)
    assertEquals(1, result.settingsCount)
    assertEquals(listOf("first", "second"), payload.books.map { it.id })
    assertEquals(listOf("first", "second"), readIds(payload.extras.getValue("bookmarks")))
    assertEquals(listOf("online://book/A/1", "online://book/A/2"), readIds(payload.extras.getValue("online")))
    assertEquals(listOf("theme"), readIds(payload.extras.getValue("settings")))
    assertEquals(1_234L, payload.books.first().positionInChapter)
  }

  @Test
  fun `selected backup excludes other books their bookmarks online books and settings`() = runTest {
    val selection = BackupBookSelection.Only(setOf("second", "online://book/A/2"))
    val result = assertIs<WebDavBackupResult.Success>(service.backup(scope = WebDavBackupScope(selection, settings = false)))
    val payload = uploaded()

    assertEquals(2, result.bookCount)
    assertEquals(0, result.settingsCount)
    assertEquals(listOf("second"), payload.books.map { it.id })
    assertEquals(listOf("second"), readIds(payload.extras.getValue("bookmarks")))
    assertEquals(listOf("online://book/A/2"), readIds(payload.extras.getValue("online")))
    assertFalse("settings" in payload.extras)
    assertTrue(settings.savedSelections.isEmpty())
  }

  @Test
  fun `backup passes the scoped book ids to organization contributors`() = runTest {
    val folders = SelectionContributor("shelfCollections", listOf("second", "online://book/A/2"))
    val testService = serviceWith(folders, online)
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf("second", "online://book/A/2")), settings = false)

    val result = assertIs<WebDavBackupDraftResult.Ready>(testService.prepare(scope)).draft
    val payload = Json.decodeFromString(WebDavBackup.serializer(), result.bytes.toString(Charsets.UTF_8))

    assertEquals(listOf(setOf("second", "online://book/A/2")), folders.scopedBookIdSelections)
    assertTrue("shelfCollections" in payload.extras)
  }

  @Test
  fun `restore maps local and contributor books before applying folder memberships`() = runTest {
    val sourceBookId = "legacy-local-id"
    val onlineBookId = "online://book/A/1"
    val folders = SelectionContributor(
      id = "shelfCollections",
      ids = listOf(sourceBookId, onlineBookId),
      restoreAfterBooks = true,
    )
    val onlineBooks = SelectionContributor(
      id = "online",
      ids = listOf(onlineBookId),
      countsAsBook = true,
      restoredBookIdMapping = mapOf(onlineBookId to "online://book/A/restored"),
    )
    val testService = serviceWith(folders, onlineBooks)
    val currentBook = book("local-book-id", 0L, name = first.content.name)
    coEvery { repository.all() } returns listOf(currentBook)
    val localEntry = backupEntry(sourceBookId, name = first.content.name)
    val payload = WebDavBackup(
      createdAt = Instant.EPOCH.toString(),
      books = listOf(localEntry),
      extras = mapOf(
        "online" to JsonArray(listOf(JsonPrimitive(onlineBookId))),
        "shelfCollections" to JsonArray(listOf(JsonPrimitive(sourceBookId), JsonPrimitive(onlineBookId))),
      ),
    )
    val snapshot = WebDavBackupSnapshot(
      label = null,
      serverName = "Library",
      createdAt = Instant.EPOCH.toString(),
      device = null,
      automatic = false,
      books = listOf(ShelfBackupBook(sourceBookId, localEntry.name), ShelfBackupBook(onlineBookId, "Online")),
      hasSettings = false,
      payload = payload,
    )
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf(sourceBookId, onlineBookId)), settings = false)

    val restored = assertIs<WebDavRestoreResult.Success>(testService.restore(snapshot, scope))

    assertEquals(2, restored.restored)
    assertEquals(
      mapOf(sourceBookId to currentBook.id.value, onlineBookId to "online://book/A/restored"),
      folders.receivedBookIdMappings.single(),
    )

    coEvery { repository.restoreBook(currentBook.id, any()) } throws IOException("write failed")
    val failed = assertIs<WebDavRestoreResult.Success>(testService.restore(snapshot, scope))
    assertEquals(1, failed.restored)
    assertEquals(
      mapOf(onlineBookId to "online://book/A/restored"),
      folders.receivedBookIdMappings.last(),
    )
  }

  @Test
  fun `books a section restored are listed even without a book table record`() = runTest {
    val onlineBookId = "online://book/A/1"
    val onlineBooks = SelectionContributor(
      id = "online",
      ids = listOf(onlineBookId),
      countsAsBook = true,
      restoredBookIdMapping = mapOf(onlineBookId to onlineBookId),
      restoredBooks = listOf(
        ShelfBackupRestoredBook(
          backupId = onlineBookId,
          bookId = onlineBookId,
          name = "凡人修仙传",
          chapterLabel = "第2集",
        ),
      ),
    )
    val testService = serviceWith(onlineBooks)
    // an online book never reaches the book table, so nothing here can name it
    coEvery { repository.all() } returns emptyList()
    val payload = WebDavBackup(
      createdAt = Instant.EPOCH.toString(),
      books = emptyList(),
      extras = mapOf("online" to JsonArray(listOf(JsonPrimitive(onlineBookId)))),
    )
    val snapshot = WebDavBackupSnapshot(
      label = null,
      serverName = "Library",
      createdAt = Instant.EPOCH.toString(),
      device = null,
      automatic = false,
      books = listOf(ShelfBackupBook(onlineBookId, "凡人修仙传")),
      hasSettings = false,
      payload = payload,
    )

    val result = assertIs<WebDavRestoreResult.Success>(testService.restore(snapshot))

    assertEquals(1, result.restored)
    assertEquals(listOf("凡人修仙传"), result.books.map { it.name })
    assertEquals(listOf("第2集"), result.books.map { it.chapterLabel })
    assertEquals(listOf(onlineBookId), result.books.map { it.bookId })
  }

  @Test
  fun `a section book without an id mapping is still listed`() = runTest {
    val onlineBookId = "online://book/A/1"
    val onlineBooks = SelectionContributor(
      id = "online",
      ids = listOf(onlineBookId),
      countsAsBook = true,
      restoredBooks = listOf(
        ShelfBackupRestoredBook(backupId = onlineBookId, bookId = onlineBookId, name = "Online"),
      ),
    )
    val testService = serviceWith(onlineBooks)
    coEvery { repository.all() } returns emptyList()
    val payload = WebDavBackup(
      createdAt = Instant.EPOCH.toString(),
      books = emptyList(),
      extras = mapOf("online" to JsonArray(listOf(JsonPrimitive(onlineBookId)))),
    )
    val snapshot = WebDavBackupSnapshot(
      label = null,
      serverName = "Library",
      createdAt = Instant.EPOCH.toString(),
      device = null,
      automatic = false,
      books = listOf(ShelfBackupBook(onlineBookId, "Online")),
      hasSettings = false,
      payload = payload,
    )

    val result = assertIs<WebDavRestoreResult.Success>(testService.restore(snapshot))

    assertEquals(listOf("Online"), result.books.map { it.name })
  }

  @Test
  fun `duplicate backup ids are restored only once`() = runTest {
    val entry = backupEntry("first")
    val payload = WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(entry, entry))

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot(entry, payload = payload)))

    assertEquals(1, result.restored)
    assertEquals(1, result.total)
    assertEquals(1, result.books.size)
    assertRestoredPosition(first.id, first.content.currentChapter, entry.positionInChapter)
  }

  @Test
  fun `duplicate missing books produce one skipped result row`() = runTest {
    val entry = backupEntry("missing")
    val payload = WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(entry, entry))

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot(entry, payload = payload)))

    assertEquals(0, result.restored)
    assertEquals(1, result.total)
    assertEquals(listOf(entry.id), result.skipped.map { it.backupId })
  }

  @Test
  fun `cancellation while describing backup progress is not converted into a read failure`() = runTest {
    coEvery { chapterRepo.get(any()) } throws CancellationException("cancelled")
    files[backupPath] = Json.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(backupEntry("first"))),
    )

    assertFailsWith<CancellationException> { service.read() }
  }

  @Test
  fun `restore refuses a snapshot after its source destination changes`() = runTest {
    val entry = backupEntry("first")
    val sourceLocation = checkNotNull(service.currentLocation())
    val snapshot = snapshot(entry, sourceLocation)
    service.setLocation(config.id, server.url("/dav/other").toString())

    val result = service.restore(snapshot)

    assertIs<WebDavRestoreResult.Failure>(result)
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
    assertTrue(bookmarks.restoredIds.isEmpty())
    assertTrue(online.restoredIds.isEmpty())
    assertTrue(settings.restoredIds.isEmpty())
  }

  @Test
  fun `the read snapshot carries the progress the backup recorded`() = runTest {
    // an episode the device has no chapter row for: the label still has to come
    // out of the id, because that is all a failed restore leaves the user with
    coEvery { chapterRepo.get(any()) } returns null
    val entry = backupEntry("first").copy(currentChapter = "https://host/books/first/0032%20%E7%AC%AC1%E9%9B%86.mp3")

    files[backupPath] = Json.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(entry)),
    )
    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot

    val book = snapshot.books.single()
    assertEquals("0032 第1集", book.chapterLabel)
    assertEquals(1, book.chapterCount)
  }

  @Test
  fun `a chapter row names the recorded episode when the id is opaque`() = runTest {
    val chapter = Chapter(ChapterId("opaque-file-id"), "第25集 捞尸人", 60_000, Instant.EPOCH, 1, emptyList())
    coEvery { chapterRepo.get(any()) } returns chapter
    val entry = backupEntry("second").copy(currentChapter = "opaque-file-id")

    files[backupPath] = Json.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(entry)),
    )
    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot

    assertEquals("第25集 捞尸人", snapshot.books.single().chapterLabel)
  }

  @Test
  fun `settings only backup and restore never access the book repository`() = runTest {
    val scope = WebDavBackupScope(books = null, settings = true)
    val result = assertIs<WebDavBackupResult.Success>(service.backup(scope = scope))
    val payload = uploaded()
    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot
    val restored = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot, scope))

    assertEquals(0, result.bookCount)
    assertEquals(1, result.settingsCount)
    assertTrue(payload.books.isEmpty())
    assertEquals(setOf("settings"), payload.extras.keys)
    assertEquals(1, restored.settingsRestored)
    assertEquals(0, restored.total)
    coVerify(exactly = 0) { val _ = repository.all() }
    coVerify(exactly = 0) { val _ = repository.incompleteCount() }
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
    assertTrue(bookmarks.savedSelections.isEmpty())
    assertTrue(online.savedSelections.isEmpty())
  }

  @Test
  fun `empty selected books with settings behaves as settings only`() = runTest {
    val result = assertIs<WebDavBackupResult.Success>(
      service.backup(scope = WebDavBackupScope(BackupBookSelection.Only(emptySet()), settings = true)),
    )

    assertEquals(0, result.bookCount)
    assertEquals(setOf("settings"), uploaded().extras.keys)
    coVerify(exactly = 0) { val _ = repository.all() }
  }

  @Test
  fun `empty selected books without settings never upload`() = runTest {
    assertFalse(service.backup(scope = WebDavBackupScope(BackupBookSelection.Only(emptySet()), false)) is WebDavBackupResult.Success)
    assertTrue(requests.isEmpty())
    coVerify(exactly = 0) { val _ = repository.all() }
  }

  @Test
  fun `automatic backup drops selected books that are no longer on the shelf`() = runTest {
    // A persisted selection survives the deletion of one of its books. Failing every run
    // would leave the automatic backup permanently broken with no way to recover.
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf("first", "deleted-book")), settings = false)

    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(scope, automatic = true)).draft

    assertTrue(draft.bookCount >= 1, "the surviving book must still be backed up")
  }

  @Test
  fun `manual backup still rejects a selection with a missing book`() = runTest {
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf("first", "deleted-book")), settings = false)

    assertIs<WebDavBackupDraftResult.Failure>(service.prepare(scope, automatic = false))
  }

  @Test
  fun `automatic backup still fails when every selected book is gone`() = runTest {
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf("gone-one", "gone-two")), settings = false)

    // Nothing survives the cleanup, so the draft must not become a successful empty backup.
    val result = service.prepare(scope, automatic = true)
    assertTrue(
      result is WebDavBackupDraftResult.Failure || result is WebDavBackupDraftResult.EmptyShelf,
      "unexpected result: $result",
    )
  }

  @Test
  fun `selected restore updates only chosen books and associated sections`() = runTest {
    assertIs<WebDavBackupResult.Success>(service.backup())
    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot
    val scope = WebDavBackupScope(BackupBookSelection.Only(setOf("second", "online://book/A/2")), false)

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot, scope))

    assertEquals(2, result.restored)
    assertEquals(2, result.total)
    assertEquals(0, result.settingsRestored)
    // Only the shelf book has a row here; the online section keeps its own copy.
    assertEquals(listOf(second.content.name), result.books.map { it.name })
    assertEquals(emptyList(), result.skipped)
    assertRestoredPosition(second.id, second.content.currentChapter, 5_678L)
    coVerify(exactly = 1) { repository.restoreBook(second.id, any()) }
    coVerify(exactly = 0) { repository.restoreBook(first.id, any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(first.id, any(), any(), any()) }
    assertEquals(listOf("second"), bookmarks.restoredIds)
    assertEquals(listOf("online://book/A/2"), online.restoredIds)
    assertTrue(settings.restoredIds.isEmpty())

    val withSettings = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot, scope.copy(settings = true)))
    assertEquals(1, withSettings.settingsRestored)
    assertEquals(listOf("theme"), settings.restoredIds)
  }

  @Test
  fun `new drafts explicitly encode the root backup version`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    val root = assertIs<kotlinx.serialization.json.JsonObject>(Json.parseToJsonElement(draft.bytes.toString(Charsets.UTF_8)))

    assertEquals(JsonPrimitive(WebDavBackup.CURRENT_VERSION), root["version"])
  }

  @Test
  fun `legacy backup without a version field remains readable and restorable`() = runTest {
    files[backupPath] = """{
      "createdAt":"2020-01-01T00:00:00Z",
      "books":[{"id":"first","name":"first","isActive":true,"currentChapter":"first/chapter.mp3",
      "positionInChapter":321,"lastPlayedAt":"1970-01-01T00:00:00Z","playbackSpeed":1.25,
      "skipSilence":false,"chapterCount":1,"totalDurationMs":60000}]
    }"""

    val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot
    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot))

    assertEquals(1, result.restored)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(first.id, first.content.currentChapter, 321L)
  }

  @Test
  fun `ambiguous remote paths and metadata never restore an arbitrary server book`() = runTest {
    val a = book("https://nas-a.test/books/42", 100L, "Novel")
    val b = book("https://nas-b.test/books/42", 200L, "Novel")
    val entry = backupEntry("https://old.test/books/42")
    coEvery { repository.all() } returns listOf(a, b)

    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot(entry), WebDavBackupScope(BackupBookSelection.Only(setOf(entry.id)), false)),
    )

    assertEquals(0, result.restored)
    assertEquals(1, result.total)
    assertEquals(1, result.missingWebDav)
    assertEquals(listOf("Novel"), result.warnings)
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
  }

  @Test
  fun `exact book id wins over matching paths on another server`() = runTest {
    val a = book("https://nas-a.test/books/42", 100L, "Novel")
    val b = book("https://nas-b.test/books/42", 200L, "Novel")
    coEvery { repository.all() } returns listOf(a, b)

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot(backupEntry(b.id.value))))

    assertEquals(1, result.restored)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(b.id, b.content.currentChapter, 4_321L)
    coVerify(exactly = 0) { repository.restoreBook(a.id, any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(a.id, any(), any(), any()) }
  }

  @Test
  fun `exact identity is reserved before fallback regardless of backup order`() = runTest {
    val local = book("content://device/exact", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val exact = backupEntry(local.id.value).copy(positionInChapter = 15_000L)
    val inferred = backupEntry("content://old/duplicate").copy(
      currentChapter = local.content.currentChapter.value,
      positionInChapter = 55_000L,
      playbackSpeed = 1.75f,
    )
    for (entries in listOf(listOf(exact, inferred), listOf(inferred, exact))) {
      val snapshot = snapshot(exact, payload = WebDavBackup(createdAt = "", books = entries))
      val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot))
      assertEquals(1, result.restored)
      assertEquals(2, result.total)
      assertEquals(listOf("Novel"), result.warnings)
    }
    assertRestoredPosition(local.id, local.content.currentChapter, 15_000L, count = 2)
    assertTrue(restoredContents.all { it.playbackSpeed == 1.25f })
  }

  @Test
  fun `competing inferred identities cannot choose one local book by backup order`() = runTest {
    val local = book("content://device/current", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val firstGuess = backupEntry("content://old/first")
    val secondGuess = backupEntry("content://old/second")
    for (entries in listOf(listOf(firstGuess, secondGuess), listOf(secondGuess, firstGuess))) {
      val snapshot = snapshot(firstGuess, payload = WebDavBackup(createdAt = "", books = entries))
      val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot))
      assertEquals(0, result.restored)
      assertEquals(2, result.total)
      assertEquals(listOf("Novel", "Novel"), result.warnings)
    }
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
  }

  @Test
  fun `same metadata does not prevent two distinct exact identities from restoring`() = runTest {
    val a = book("content://device/A", 100L, "Novel")
    val b = book("content://device/B", 200L, "Novel")
    coEvery { repository.all() } returns listOf(a, b)
    val aEntry = backupEntry(a.id.value).copy(positionInChapter = 15_000L)
    val bEntry = backupEntry(b.id.value).copy(positionInChapter = 25_000L)
    val snapshot = snapshot(aEntry, payload = WebDavBackup(createdAt = "", books = listOf(bEntry, aEntry)))

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot))

    assertEquals(2, result.restored)
    assertEquals(2, result.total)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(a.id, a.content.currentChapter, 15_000L)
    assertRestoredPosition(b.id, b.content.currentChapter, 25_000L)
  }

  @Test
  fun `selected exact restore ignores an unselected competing fallback`() = runTest {
    val local = book("content://device/exact", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val exact = backupEntry(local.id.value).copy(positionInChapter = 15_000L)
    val inferred = backupEntry("content://old/duplicate").copy(currentChapter = local.content.currentChapter.value)
    val snapshot = snapshot(exact, payload = WebDavBackup(createdAt = "", books = listOf(inferred, exact)))

    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot, WebDavBackupScope(BackupBookSelection.Only(setOf(exact.id)), false)),
    )

    assertEquals(1, result.restored)
    assertEquals(1, result.total)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(local.id, local.content.currentChapter, 15_000L)
  }

  @Test
  fun `restore commits position settings and original played time in one repository operation`() = runTest {
    val local = book("content://device/atomic", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val playedAt = Instant.parse("2018-02-03T04:05:06Z")
    val entry = backupEntry(local.id.value).copy(
      positionInChapter = 15_000L,
      lastPlayedAt = playedAt.toString(),
      skipIntro = 1_000L,
      skipOutro = 2_000L,
      gain = 3f,
    )

    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot(entry)))

    assertEquals(1, result.restored)
    assertEquals(
      local.content.copy(
        currentChapter = local.content.currentChapter,
        positionInChapter = 15_000L,
        lastPlayedAt = playedAt,
        playbackSpeed = 1.25f,
        skipSilence = true,
        skipIntro = 1_000L,
        skipOutro = 2_000L,
        gain = 3f,
      ),
      restoredContents.single(),
    )
    coVerify(exactly = 1) { repository.restoreBook(local.id, any()) }
    coVerify(exactly = 0) { repository.updateBook(any(), any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
  }

  @Test
  fun `cloud backup never falls back to matching title or another provider path`() = runTest {
    val local = book("cloud://other/account/folder", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot(backupEntry("cloud://quark/account/folder"))),
    )
    assertEquals(0, result.restored)
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
  }

  @Test
  fun `cloud backup restores an exact stable identity`() = runTest {
    val local = book("cloud://quark/account/folder", 100L, "Novel")
    coEvery { repository.all() } returns listOf(local)
    val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot(backupEntry(local.id.value))))
    assertEquals(1, result.restored)
    assertRestoredPosition(local.id, local.content.currentChapter, 4_321L)
  }

  @Test
  fun `unique metadata can disambiguate books sharing a remote folder path`() = runTest {
    val a = book("https://nas-a.test/books/42", 100L, "Different novel")
    val b = book("https://nas-b.test/books/42", 200L, "Novel")
    coEvery { repository.all() } returns listOf(a, b)

    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot(backupEntry("https://old.test/books/42"))),
    )

    assertEquals(1, result.restored)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(b.id, b.content.currentChapter, 4_321L)
    coVerify(exactly = 0) { repository.restoreBook(a.id, any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(a.id, any(), any(), any()) }
  }

  @Test
  fun `a unique remote path still restores across a changed host and title`() = runTest {
    val local = book("https://new.test/books/42", 100L, "Renamed on device")
    coEvery { repository.all() } returns listOf(local)

    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot(backupEntry("https://old.test/books/42", "Old title"))),
    )

    assertEquals(1, result.restored)
    assertTrue(result.warnings.isEmpty())
    assertRestoredPosition(local.id, local.content.currentChapter, 4_321L)
  }

  @Test
  fun `an unmatched local book is reported without changing another book`() = runTest {
    val result = assertIs<WebDavRestoreResult.Success>(
      service.restore(snapshot(backupEntry("content://old/missing", "Missing book"))),
    )

    assertEquals(0, result.restored)
    assertEquals(1, result.total)
    assertEquals(listOf("Missing book"), result.warnings)
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
    coVerify(exactly = 0) { repository.updatePlaybackPosition(any(), any(), any(), any()) }
  }

  @Test
  fun `legacy version one and two restore playback without settings or device metadata`() = runTest {
    for (version in listOf(1, 2)) {
      files[backupPath] = """{
        "version":$version,"createdAt":"2020-01-01T00:00:00Z",
        "books":[{"id":"first","name":"first","isActive":true,"currentChapter":"first/chapter.mp3",
        "positionInChapter":321,"lastPlayedAt":"1970-01-01T00:00:00Z","playbackSpeed":1.25,
        "skipSilence":false,"chapterCount":1,"totalDurationMs":60000}]
      }"""
      val snapshot = assertIs<WebDavBackupReadResult.Success>(service.read()).snapshot
      assertEquals(listOf("first"), snapshot.books.map { it.id })
      assertFalse(snapshot.hasSettings)
      val result = assertIs<WebDavRestoreResult.Success>(service.restore(snapshot))
      assertEquals(1, result.restored)
      assertEquals(1, result.total)
    }
    assertRestoredPosition(first.id, first.content.currentChapter, 321L, count = 2)
  }

  @Test
  fun `future version is rejected before restoration`() = runTest {
    files[backupPath] = """{"version":${WebDavBackup.CURRENT_VERSION + 1},"createdAt":"now","books":[]}"""

    assertIs<WebDavBackupReadResult.Failure>(service.read())
    assertIs<WebDavRestoreResult.Failure>(service.restore())
    coVerify(exactly = 0) { repository.restoreBook(any(), any()) }
  }

  @Test
  fun `invalid backup is rejected before restoration`() = runTest {
    files[backupPath] = "not a backup"
    assertIs<WebDavBackupReadResult.Failure>(service.read())
    coVerify(exactly = 0) { val _ = repository.all() }
  }

  @Test
  fun `a contributor failure prevents uploading a partial backup`() = runTest {
    online.saveFailure = IOException("online store unavailable")

    assertIs<WebDavBackupResult.Failure>(service.backup())
    assertTrue(requests.isEmpty())
  }

  @Test
  fun `cancellation building a section propagates without uploading`() = runTest {
    online.saveFailure = CancellationException("cancel backup")

    assertFailsWith<CancellationException> { service.backup() }
    assertTrue(requests.isEmpty())
  }

  @Test
  fun `selected missing book never silently produces a partial backup`() = runTest {
    val result = service.backup(scope = WebDavBackupScope(BackupBookSelection.Only(setOf("first", "missing")), false))

    assertFalse(result is WebDavBackupResult.Success)
    assertTrue(requests.isEmpty())
  }

  @Test
  fun `unselected import does not block a complete selected book`() = runTest {
    every { imports.chapterTotals() } returns mapOf(second.id to 200)
    coEvery { repository.incompleteCount() } returns 1

    assertIs<WebDavBackupResult.Success>(
      service.backup(scope = WebDavBackupScope(BackupBookSelection.Only(setOf("first")), false)),
    )
    assertEquals(listOf("first"), uploaded().books.map { it.id })
  }

  @Test
  fun `selected unfinished import never uploads truncated chapters`() = runTest {
    every { imports.chapterTotals() } returns mapOf(first.id to 200)

    assertIs<WebDavBackupResult.BooksLoading>(
      service.backup(scope = WebDavBackupScope(BackupBookSelection.Only(setOf("first")), false)),
    )
    assertTrue(requests.isEmpty())
  }

  @Test
  fun `automatic upload still protects a foreign file without a strong entity tag`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val foreign = Json.decodeFromString(WebDavBackup.serializer(), draft.bytes.toString(Charsets.UTF_8))
      .copy(deviceId = "another-install", automatic = false)
    val replacement = Json.encodeToString(WebDavBackup.serializer(), foreign)
    files[backupPath] = replacement
    entityTag = null

    assertIs<WebDavBackupResult.Protected>(service.upload(draft, null, protectForeign = true))

    assertEquals(replacement, files[backupPath])
    assertEquals(listOf("GET"), requests.map { it.method })
  }

  @Test
  fun `automatic upload replaces its own unchanged file only with the downloaded strong entity tag`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    files[backupPath] = draft.bytes.toString(Charsets.UTF_8)

    assertIs<WebDavBackupResult.Success>(service.upload(draft, null, protectForeign = true))

    assertEquals(listOf("GET", "PUT", "MOVE"), requests.map { it.method })
    val move = requests.last()
    assertEquals("T", move.headers["Overwrite"])
    assertEquals("<${server.url(backupPath)}> ([\"revision-1\"])", move.headers["If"])
    assertEquals(draft.bytes.toString(Charsets.UTF_8), files[backupPath])
  }

  @Test
  fun `automatic upload creates an absent file without permission to replace a new one`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft

    assertIs<WebDavBackupResult.Success>(service.upload(draft, null, protectForeign = true))

    assertEquals(listOf("GET", "PUT", "MOVE"), requests.map { it.method })
    assertEquals("F", requests.last().headers["Overwrite"])
    assertEquals(null, requests.last().headers["If"])
    assertEquals(draft.bytes.toString(Charsets.UTF_8), files[backupPath])
  }

  @Test
  fun `automatic upload protects a foreign replacement written after the ownership check`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    files[backupPath] = draft.bytes.toString(Charsets.UTF_8)
    val foreign = Json.decodeFromString(WebDavBackup.serializer(), draft.bytes.toString(Charsets.UTF_8))
      .copy(deviceId = "another-install", automatic = false)
    val replacement = Json.encodeToString(WebDavBackup.serializer(), foreign)
    beforeMove = {
      files[backupPath] = replacement
      entityTag = "\"revision-2\""
    }

    assertIs<WebDavBackupResult.Protected>(service.upload(draft, null, protectForeign = true))

    assertEquals(replacement, files[backupPath])
    assertEquals(setOf(backupPath), files.keys)
    assertEquals(listOf("GET", "PUT", "MOVE", "DELETE"), requests.map { it.method })
    assertEquals("<${server.url(backupPath)}> ([\"revision-1\"])", requests.single { it.method == "MOVE" }.headers["If"])
  }

  @Test
  fun `automatic upload protects a backup created after a missing file check`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val replacement = "another device just created this backup"
    beforeMove = { files[backupPath] = replacement }

    assertIs<WebDavBackupResult.Protected>(service.upload(draft, null, protectForeign = true))

    assertEquals(replacement, files[backupPath])
    assertEquals(setOf(backupPath), files.keys)
    assertEquals("F", requests.single { it.method == "MOVE" }.headers["Overwrite"])
    assertEquals(listOf("GET", "PUT", "MOVE", "DELETE"), requests.map { it.method })
  }

  @Test
  fun `automatic upload replaces its own file when the server supplies no strong entity tag`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare(automatic = true)).draft
    val existing = draft.bytes.toString(Charsets.UTF_8)
    files[backupPath] = existing
    // GET may omit an ETag or send a weak one. The file is provably this install's own
    // automatic backup, so the write proceeds instead of stalling the automatic backup.
    for (tag in listOf(null, "W/\"revision-1\"")) {
      entityTag = tag

      assertIs<WebDavBackupResult.Success>(service.upload(draft, null, protectForeign = true))

      assertEquals(existing, files[backupPath])
    }
    assertEquals(listOf("GET", "PUT", "MOVE", "GET", "PUT", "MOVE"), requests.map { it.method })
    assertEquals(listOf(null, null), requests.filter { it.method == "MOVE" }.map { it.headers["If"] })
  }

  @Test
  fun `automatic upload protects any foreign install even with fewer books`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    val foreign = Json.decodeFromString(WebDavBackup.serializer(), draft.bytes.toString(Charsets.UTF_8))
      .copy(books = emptyList(), extras = emptyMap(), automatic = true, deviceId = "another-install")
    files[backupPath] = Json.encodeToString(WebDavBackup.serializer(), foreign)

    assertIs<WebDavBackupResult.Protected>(service.upload(draft, null, protectForeign = true))
    assertEquals(listOf("GET"), requests.map { it.method })
    assertEquals("another-install", uploaded().deviceId)
  }

  @Test
  fun `automatic upload protects manual backup from the same install`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = draft.bytes.toString(Charsets.UTF_8)

    assertIs<WebDavBackupResult.Protected>(service.upload(draft, null, protectForeign = true))
    assertEquals(listOf("GET"), requests.map { it.method })
  }

  @Test
  fun `automatic upload never overwrites an unreadable existing backup`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "corrupt existing backup"

    assertFalse(service.upload(draft, null, protectForeign = true) is WebDavBackupResult.Success)
    assertEquals(listOf("GET"), requests.map { it.method })
    assertEquals("corrupt existing backup", files[backupPath])
  }

  @Test
  fun `failed upload preserves the previous backup`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "previous backup"
    writeStatus = 503

    assertIs<WebDavBackupResult.Failure>(service.upload(draft, null))
    assertEquals("previous backup", files[backupPath])
  }

  @Test
  fun `rejected upload keeps the previous backup and reports forbidden`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "previous backup"
    writeStatus = 403

    val failure = assertIs<WebDavBackupResult.Failure>(service.upload(draft, null))

    assertEquals(403, failure.httpStatus)
    assertEquals(WebDavFailureCause.AccessDenied, failure.cause)
    assertTrue(failure.reason.startsWith("Access denied"), failure.reason)
    assertEquals("previous backup", files[backupPath])
  }

  @Test
  fun `rejected upload with expired credentials reports authentication`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "previous backup"
    writeStatus = 401

    val failure = assertIs<WebDavBackupResult.Failure>(service.upload(draft, null))

    assertEquals(401, failure.httpStatus)
    assertEquals(WebDavFailureCause.Authentication, failure.cause)
    assertTrue(failure.reason.startsWith("Authentication failed"), failure.reason)
    assertEquals("previous backup", files[backupPath])
  }

  @Test
  fun `network failure checking an existing automatic backup never overwrites it`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "previous backup"
    readStatus = 503

    assertIs<WebDavBackupResult.Failure>(service.upload(draft, null, protectForeign = true))

    assertEquals(listOf("GET"), requests.map { it.method })
    assertEquals("previous backup", files[backupPath])
  }

  @Test
  fun `failed atomic commit keeps the prior backup and never puts directly over it`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    files[backupPath] = "previous backup"
    moveStatus = 405

    assertIs<WebDavBackupResult.Failure>(service.upload(draft, null))

    assertEquals("previous backup", files[backupPath])
    assertTrue(requests.any { it.method == "MOVE" })
    assertTrue(requests.filter { it.method == "PUT" }.all { it.url.encodedPath != backupPath })
  }

  @Test
  fun `target change during staging prevents move and removes the temporary file`() = runTest {
    val draft = assertIs<WebDavBackupDraftResult.Ready>(service.prepare()).draft
    val expected = checkNotNull(service.currentLocation())
    afterStaging = {
      kotlinx.coroutines.runBlocking {
        target.updateData { it.copy(folderUrl = server.url("/dav/other").toString()) }
      }
    }

    val result = service.upload(
      draft = draft,
      label = null,
      protectForeign = false,
      expectedLocation = expected,
      expectedFileName = WebDavBackup.FILE_NAME,
    ) { true }

    assertIs<WebDavBackupResult.Failure>(result)
    assertEquals(listOf("PUT", "DELETE"), requests.map { it.method })
    assertFalse(files.keys.any { it.contains(".upload") })
    assertFalse(files.containsKey(backupPath))
  }

  @Test
  fun `successful upload commits a staged file with an atomic move`() = runTest {
    assertIs<WebDavBackupResult.Success>(service.backup())

    assertEquals(listOf("PUT", "MOVE"), requests.map { it.method })
    assertTrue(requests.first().url.encodedPath != backupPath)
    assertEquals(backupPath, URI(requests.last().headers["Destination"]).rawPath)
    assertEquals(4, uploaded().books.size + readIds(uploaded().extras.getValue("online")).size)
  }

  private fun serviceWith(vararg contributors: ShelfBackupContributor): WebDavBackupService {
    return WebDavBackupService(
      WebDavClient(),
      resolver,
      repository,
      chapterRepo,
      imports,
      servers,
      target,
      contributors.toSet(),
      emptySet(),
      emptySet(),
      emptySet(),
    )
  }

  private fun assertRestoredPosition(
    id: BookId,
    chapter: ChapterId,
    position: Long,
    count: Int = 1,
  ) {
    coVerify(exactly = count) { repository.restoreBook(id, any()) }
    assertEquals(
      List(count) { chapter to position },
      restoredContents.filter { it.id == id }.map {
        it.currentChapter to
          it.positionInChapter
      },
    )
  }

  private val backupPath: String get() = "/dav/backups/${WebDavBackup.FILE_NAME}"

  private fun uploaded(): WebDavBackup = Json.decodeFromString(WebDavBackup.serializer(), checkNotNull(files[backupPath]))

  private fun response(
    code: Int,
    body: String = "",
  ): MockResponse = MockResponse.Builder().code(code).body(body).build()

  private class SelectionContributor(
    override val id: String,
    private val ids: List<String>,
    private val countsAsBook: Boolean = false,
    override val kind: ShelfBackupKind = ShelfBackupKind.Books,
    override val restoreAfterBooks: Boolean = false,
    private val restoredBookIdMapping: Map<String, String> = emptyMap(),
    private val restoredBooks: List<ShelfBackupRestoredBook> = emptyList(),
  ) : ShelfBackupContributor {
    val savedSelections = mutableListOf<BackupBookSelection>()
    val scopedBookIdSelections = mutableListOf<Set<String>>()
    val restoredIds = mutableListOf<String>()
    val receivedBookIdMappings = mutableListOf<Map<String, String>>()
    var saveFailure: Exception? = null

    override suspend fun save(selection: BackupBookSelection): ShelfBackupContribution {
      saveFailure?.let { throw it }
      savedSelections += selection
      val chosen = ids.filter { selection.includes(it) }
      return ShelfBackupContribution(chosen.size, JsonArray(chosen.map(::JsonPrimitive)), countsAsBook)
    }

    override suspend fun save(
      selection: BackupBookSelection,
      bookIds: Set<String>,
    ): ShelfBackupContribution {
      scopedBookIdSelections += bookIds
      return save(selection)
    }

    override suspend fun restore(
      payload: JsonElement,
      selection: BackupBookSelection,
    ): ShelfBackupRestore {
      val chosen = readIds(payload).filter { selection.includes(it) }
      restoredIds += chosen
      return ShelfBackupRestore(chosen.size, chosen.size, countsAsBook)
    }

    override suspend fun restore(
      payload: JsonElement,
      selection: BackupBookSelection,
      bookIdMapping: Map<String, String>,
    ): ShelfBackupRestore {
      receivedBookIdMappings += bookIdMapping.toMap()
      return restore(payload, selection).copy(
        restoredBookIdMapping = restoredBookIdMapping.filterKeys(selection::includes),
        restoredBooks = restoredBooks.filter { selection.includes(it.backupId) },
      )
    }

    override suspend fun books(): List<ShelfBackupBook> = if (countsAsBook) ids.map { ShelfBackupBook(it, it) } else emptyList()

    override fun booksIn(payload: JsonElement): List<ShelfBackupBook> =
      if (countsAsBook) readIds(payload).map { ShelfBackupBook(it, it) } else emptyList()
  }

  private companion object {
    fun readIds(payload: JsonElement): List<String> = (payload as JsonArray).map { (it as JsonPrimitive).content }

    fun book(
      id: String,
      position: Long,
      name: String = id,
    ): Book {
      val chapter = Chapter(ChapterId("$id/chapter.mp3"), "chapter", 60_000, Instant.EPOCH, 1, emptyList())
      return Book(
        BookContent(
          BookId(id), 1f, false, true, Instant.EPOCH, null, name, Instant.EPOCH,
          listOf(chapter.id), chapter.id, position, null, 0f, null, null, null, null,
        ),
        listOf(chapter),
      )
    }

    fun backupEntry(
      id: String,
      name: String = "Novel",
    ): WebDavBackupBook = WebDavBackupBook(
      id = id,
      name = name,
      isActive = true,
      currentChapter = "$id/chapter.mp3",
      positionInChapter = 4_321L,
      lastPlayedAt = Instant.EPOCH.toString(),
      playbackSpeed = 1.25f,
      skipSilence = true,
      chapterCount = 1,
      totalDurationMs = 60_000L,
    )

    fun snapshot(
      entry: WebDavBackupBook,
      sourceLocation: WebDavBackupLocation? = null,
      payload: WebDavBackup = WebDavBackup(createdAt = Instant.EPOCH.toString(), books = listOf(entry)),
    ): WebDavBackupSnapshot = WebDavBackupSnapshot(
      label = null,
      serverName = "Library",
      createdAt = Instant.EPOCH.toString(),
      device = null,
      automatic = false,
      books = listOf(ShelfBackupBook(entry.id, entry.name)),
      hasSettings = false,
      payload = payload,
      sourceLocation = sourceLocation,
    )
  }
}
