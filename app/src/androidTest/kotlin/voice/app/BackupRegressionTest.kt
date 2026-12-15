@file:Suppress("ktlint:standard:max-line-length")

package voice.app

import android.app.Application
import android.util.Log
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.backup.BackupBookSelection
import voice.core.data.backup.BookImportState
import voice.core.data.repo.BookContentRepoImpl
import voice.core.data.repo.BookRepositoryImpl
import voice.core.data.repo.ChapterRepoImpl
import voice.core.data.repo.internals.AppDb
import voice.core.webdav.KeystoreWebDavSecrets
import voice.core.webdav.WebDavBackup
import voice.core.webdav.WebDavBackupBook
import voice.core.webdav.WebDavBackupDeleteResult
import voice.core.webdav.WebDavBackupListResult
import voice.core.webdav.WebDavBackupLocation
import voice.core.webdav.WebDavBackupReadResult
import voice.core.webdav.WebDavBackupScope
import voice.core.webdav.WebDavBackupService
import voice.core.webdav.WebDavBackupTarget
import voice.core.webdav.WebDavBackupTargetStatus
import voice.core.webdav.WebDavClient
import voice.core.webdav.WebDavCredentialResolver
import voice.core.webdav.WebDavRestoreResult
import voice.core.webdav.WebDavServer
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.time.Instant
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Device regressions: real HTTP, Android Room/DataStore/Keystore, and the production backup service. */
@RunWith(AndroidJUnit4::class)
class BackupRegressionTest {

  @Test
  fun bak01_replacedBackupCollectionIsPreserved() = runCase("BAK-01-race") { fixture ->
    assertIs<WebDavBackupListResult.Success>(fixture.service.backups())
    fixture.dav.replaceOnDelete = true

    val result = fixture.service.deleteBackups(setOf(WebDavBackup.FILE_NAME), fixture.location)
    fixture.record(
      "result",
      buildJsonObject {
        put("outcome", result.toString())
        if (result is WebDavBackupDeleteResult.Completed) {
          put("deleted", JsonArray(result.deleted.map(::JsonPrimitive)))
          put("failed", JsonArray(result.failed.map(::JsonPrimitive)))
        }
      },
    )
    fixture.dav.assertHealthy()
    assertEquals(2, fixture.dav.requests.count { it.method == "PROPFIND" }, "UI listing and fresh cleanup listing must both execute")
    assertEquals(1, fixture.dav.requests.count { it.method == "DELETE" }, "The controlled replacement race must be exercised")
    assertTrue(fixture.dav.replacementOccurred, "The server must replace the regular file before evaluating DELETE")
    assertTrue(fixture.dav.sentinelExists, "BAK-01: deleting the selected file must preserve a replacement collection and its child")
    assertTrue(fixture.dav.unselectedExists, "An unselected file must remain")
    val completed = assertIs<WebDavBackupDeleteResult.Completed>(result)
    assertFalse(WebDavBackup.FILE_NAME in completed.deleted)
    assertTrue(WebDavBackup.FILE_NAME in completed.failed)
  }

  @Test
  fun bak01_failedResourceTypeCannotAuthorizeDelete() = runCase("BAK-01-failed-type") { fixture ->
    assertIs<WebDavBackupListResult.Success>(fixture.service.backups())
    fixture.dav.replaceWithCollection()
    fixture.dav.failedResourceType = true

    val result = fixture.service.deleteBackups(setOf(WebDavBackup.FILE_NAME), fixture.location)
    fixture.record("result", JsonPrimitive(result.toString()))
    fixture.dav.assertHealthy()
    assertTrue(fixture.dav.sentinelExists, "BAK-01: a 403 resourcetype property cannot authorize recursive deletion")
    assertEquals(0, fixture.dav.requests.count { it.method == "DELETE" }, "Unknown resource type must fail closed before DELETE")
    assertTrue(fixture.dav.unselectedExists)
  }

  @Test
  fun bak02_exactIdentityIsNotOverwrittenByFallback() = runCase("BAK-02") { fixture ->
    val original = fixture.seedBook()
    val exact = fixture.backupEntry(original, original.id.value, position = 15_000L, speed = 1.25f)
    val fallback = fixture.backupEntry(original, fixture.otherBookId.value, position = 90_000L, speed = 1.75f)
    fixture.dav.backupBytes = JSON.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = "2026-12-07T00:00:00Z", books = listOf(exact, fallback)),
    ).toByteArray(Charsets.UTF_8)
    fixture.record("before", rowJson(fixture.rawBook()))

    val snapshot = assertIs<WebDavBackupReadResult.Success>(
      fixture.service.readFile(WebDavBackup.FILE_NAME, fixture.location),
    ).snapshot
    val result = assertIs<WebDavRestoreResult.Success>(fixture.service.restore(snapshot, WebDavBackupScope(settings = false)))
    val after = fixture.rawBook()
    fixture.record("after", rowJson(after))
    fixture.record(
      "result",
      buildJsonObject {
        put("restored", result.restored)
        put("total", result.total)
        put("warnings", JsonArray(result.warnings.map(::JsonPrimitive)))
      },
    )
    fixture.dav.assertHealthy()
    assertEquals(15_000L, after.positionInChapter, "BAK-02: a fallback identity must not overwrite the exact identity's restored position")
    assertEquals(1.25f, after.playbackSpeed)
    assertEquals(1, result.restored, "One local book cannot count as two successful identity restorations")
    assertEquals(2, result.total)
    assertTrue(result.warnings.isNotEmpty(), "The conflicting fallback must be reported")
    assertEquals(1, fixture.db.bookContentDao().all().size)
  }

  @Test
  fun bak03_repositoryFailureLeavesEntireBookUnchanged() = runCase("BAK-03") { fixture ->
    val original = fixture.seedBook()
    fixture.repository.updatePlaybackPosition(original.id, original.currentChapter, original.positionInChapter, persist = false)
    val positionBefore = fixture.repository.positionFlow(original.id).first()
    val entry = fixture.backupEntry(original, original.id.value, position = 5_000L, speed = 1.25f)
    fixture.dav.backupBytes = JSON.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = "2026-12-07T00:00:00Z", books = listOf(entry)),
    ).toByteArray(Charsets.UTF_8)
    val snapshot = assertIs<WebDavBackupReadResult.Success>(
      fixture.service.readFile(WebDavBackup.FILE_NAME, fixture.location),
    ).snapshot
    val before = fixture.rawBook()
    fixture.installRestoreFailureTrigger(original.id)
    fixture.record("before", rowJson(before))

    val result = assertIs<WebDavRestoreResult.Success>(fixture.service.restore(snapshot, WebDavBackupScope(settings = false)))
    val after = fixture.rawBook()
    val positionAfter = fixture.repository.positionFlow(original.id).first()
    fixture.record("after", rowJson(after))
    fixture.record("positionBefore", JsonPrimitive(positionBefore.toString()))
    fixture.record("positionAfter", JsonPrimitive(positionAfter.toString()))
    fixture.record(
      "result",
      buildJsonObject {
        put("restored", result.restored)
        put("total", result.total)
        put("warnings", JsonArray(result.warnings.map(::JsonPrimitive)))
      },
    )
    assertEquals(0, result.restored, "The real SQLite trigger must reject the restored settings")
    assertEquals(1, result.total)
    assertTrue(result.warnings.isNotEmpty(), "The rejected database write must be reported")
    assertEquals(before, after, "BAK-03: a failed settings write must not leave an earlier position/time commit in Room")
    assertEquals(positionBefore, positionAfter, "A failed restore must not publish a new live position")
    assertEquals(before, fixture.repository.get(original.id)?.content, "Repository cache must agree with persisted failure state")
  }

  @Test
  fun control_stableBackupFileCanBeDeleted() = runCase("BAK-control-delete") { fixture ->
    val result = assertIs<WebDavBackupDeleteResult.Completed>(
      fixture.service.deleteBackups(setOf(WebDavBackup.FILE_NAME), fixture.location),
    )
    fixture.record("deleted", JsonArray(result.deleted.map(::JsonPrimitive)))
    fixture.dav.assertHealthy()
    assertEquals(setOf(WebDavBackup.FILE_NAME), result.deleted)
    assertTrue(result.failed.isEmpty())
    assertFalse(fixture.dav.backupExists)
    assertTrue(fixture.dav.unselectedExists)
  }

  @Test
  fun control_selectedRestoreAppliesExactEntry() = runCase("BAK-control-selection") { fixture ->
    val original = fixture.seedBook()
    val exact = fixture.backupEntry(original, original.id.value, position = 15_000L, speed = 1.25f)
    val unselected = fixture.backupEntry(original, fixture.otherBookId.value, position = 90_000L, speed = 1.75f)
    fixture.dav.backupBytes = JSON.encodeToString(
      WebDavBackup.serializer(),
      WebDavBackup(createdAt = "2026-12-07T00:00:00Z", books = listOf(exact, unselected)),
    ).toByteArray(Charsets.UTF_8)
    val snapshot = assertIs<WebDavBackupReadResult.Success>(
      fixture.service.readFile(WebDavBackup.FILE_NAME, fixture.location),
    ).snapshot
    val result = assertIs<WebDavRestoreResult.Success>(
      fixture.service.restore(
        snapshot,
        WebDavBackupScope(BackupBookSelection.Only(setOf(original.id.value)), settings = false),
      ),
    )
    val after = fixture.rawBook()
    fixture.record("after", rowJson(after))
    assertEquals(15_000L, after.positionInChapter)
    assertEquals(1.25f, after.playbackSpeed)
    assertEquals(1, result.restored)
    assertEquals(1, result.total)
    assertTrue(result.warnings.isEmpty())
  }

  private fun runCase(
    name: String,
    block: suspend (Fixture) -> Unit,
  ): Unit = runBlocking {
    withContext(Dispatchers.IO) {
      val application = ApplicationProvider.getApplicationContext<Application>()
      check(application.packageName == VALIDATION_PACKAGE) {
        "Backup regressions require the isolated validation package, got ${application.packageName}"
      }
      val fixture = Fixture(application, name)
      try {
        fixture.initialize()
        block(fixture)
        fixture.record("testStatus", JsonPrimitive("passed"))
      } catch (failure: Throwable) {
        fixture.record("testStatus", JsonPrimitive("failed: ${failure::class.java.name}: ${failure.message}"))
        throw failure
      } finally {
        fixture.close()
      }
    }
  }

  private class Fixture(
    private val application: Application,
    private val caseName: String,
  ) {
    private val runId = UUID.randomUUID().toString()
    private val runDirectory = File(application.filesDir, "validation-evidence/backup/$caseName-$runId").apply { check(mkdirs()) }
    private val evidence = linkedMapOf<String, JsonElement>()
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val db: AppDb = Room.databaseBuilder(application, AppDb::class.java, "backup-regression-$runId.db").build()
    private val contentRepository = BookContentRepoImpl(db.bookContentDao())
    private val chapterRepository = ChapterRepoImpl(db.chapterDao())
    val repository = BookRepositoryImpl(chapterRepository, contentRepository)
    val dav = ControlledDavServer(File(runDirectory, "dav"))
    val location = WebDavBackupLocation("backup-regression", "Controlled DAV", dav.baseUrl, "${dav.baseUrl}/backups")
    private val servers = dataStore("servers.json", emptyList<WebDavServer>(), ListSerializer(WebDavServer.serializer()))
    private val target = dataStore("target.json", WebDavBackupTarget(), WebDavBackupTarget.serializer())
    private val secrets = KeystoreWebDavSecrets()
    private val resolver = WebDavCredentialResolver(servers, secrets, storeScope)
    val service = WebDavBackupService(
      client = WebDavClient(),
      resolver = resolver,
      bookRepository = repository,
      chapterRepo = chapterRepository,
      importState = object : BookImportState {
        override fun chapterTotals(): Map<BookId, Int> = emptyMap()
      },
      serversStore = servers,
      targetStore = target,
      contributors = emptySet(),
      originResolvers = emptySet(),
      mountFilters = emptySet(),
      preparers = emptySet(),
    )
    private val bookDirectory = File(runDirectory, "book-A").apply { check(mkdirs()) }
    val otherBookId = BookId(File(runDirectory, "book-Z").toUri())
    private var seededId: BookId? = null

    suspend fun initialize() {
      servers.updateData {
        listOf(
          WebDavServer(
            location.serverId,
            location.serverName,
            location.serverBaseUrl,
            "validation-user",
            secrets.encrypt("validation-password"),
          ),
        )
      }
      target.updateData { WebDavBackupTarget(location.serverId, location.folderUrl, deviceId = "validation-install") }
      resolver.invalidate()
      assertEquals(WebDavBackupTargetStatus.Ready, service.targetStatus())
      record(
        "environment",
        buildJsonObject {
          put("package", application.packageName)
          put("case", caseName)
          put("runId", runId)
          put("database", db.openHelper.databaseName.orEmpty())
          put("dav", dav.baseUrl)
          put("status", "device execution; no mocked repository or transport")
        },
      )
    }

    suspend fun seedBook(): BookContent {
      val audio = File(bookDirectory, "chapter.m4a")
      InstrumentationRegistry.getInstrumentation().context.assets.open("auphonic_chapters_demo.m4a").use { input ->
        audio.outputStream().use { input.copyTo(it) }
      }
      val chapterId = ChapterId(audio.toUri())
      chapterRepository.put(Chapter(chapterId, "Chapter", DURATION_MS, Instant.EPOCH, audio.length(), emptyList()))
      val content = BookContent(
        id = BookId(bookDirectory.toUri()),
        playbackSpeed = 1f,
        skipSilence = false,
        isActive = true,
        lastPlayedAt = Instant.parse("2020-01-01T00:00:00Z"),
        author = "Validation Author",
        name = "Validation Duplicate Novel",
        addedAt = Instant.EPOCH,
        chapters = listOf(chapterId),
        currentChapter = chapterId,
        positionInChapter = 100_000L,
        cover = null,
        gain = 0f,
        genre = null,
        narrator = null,
        series = null,
        part = null,
      )
      contentRepository.put(content, persist = true)
      seededId = content.id
      assertEquals(1, repository.all().size)
      return content
    }

    fun backupEntry(
      content: BookContent,
      id: String,
      position: Long,
      speed: Float,
    ): WebDavBackupBook = WebDavBackupBook(
      id = id,
      name = content.name,
      author = content.author,
      isActive = true,
      currentChapter = content.currentChapter.value,
      positionInChapter = position,
      lastPlayedAt = "2019-06-01T00:00:00Z",
      playbackSpeed = speed,
      skipSilence = true,
      chapterCount = 1,
      totalDurationMs = DURATION_MS,
    )

    suspend fun rawBook(): BookContent = db.bookContentDao().all().single { it.id == checkNotNull(seededId) }

    fun installRestoreFailureTrigger(bookId: BookId) {
      val escapedId = bookId.value.replace("'", "''")
      val sql = """
        CREATE TRIGGER validation_reject_restored_settings
        BEFORE INSERT ON content2
        WHEN NEW.id = '$escapedId' AND NEW.playbackSpeed = 1.25
        BEGIN
          SELECT RAISE(ABORT, 'BAK03_INJECTED_SETTINGS_WRITE_FAILURE');
        END
      """.trimIndent()
      db.openHelper.writableDatabase.execSQL(sql)
      db.openHelper.writableDatabase.query(
        "SELECT name FROM sqlite_master WHERE type='trigger' AND name='validation_reject_restored_settings'",
      ).use {
        assertTrue(it.moveToFirst(), "The real SQLite failure trigger must be installed")
      }
      record("failureTriggerSql", JsonPrimitive(sql))
    }

    fun record(
      key: String,
      value: JsonElement,
    ) {
      evidence[key] = value
      evidence["server"] = dav.evidence()
      val output = File(runDirectory, "evidence.json")
      output.writeText(
        JSON.encodeToString(
          JsonElement.serializer(),
          buildJsonObject {
            evidence.forEach { (name, element) -> put(name, element) }
          },
        ),
        Charsets.UTF_8,
      )
      Log.i("BackupRegression", "$caseName $key=$value evidence=${output.absolutePath}")
    }

    suspend fun close() {
      dav.close()
      storeScope.coroutineContext[Job]?.cancelAndJoin()
      db.close()
      // Keep the isolated database and fixture evidence for the controller to collect.
    }

    private fun <T> dataStore(
      name: String,
      initial: T,
      serializer: KSerializer<T>,
    ): DataStore<T> = DataStoreFactory.create(
      serializer = object : Serializer<T> {
        override val defaultValue: T = initial
        override suspend fun readFrom(input: InputStream): T = JSON.decodeFromString(serializer, input.readBytes().toString(Charsets.UTF_8))
        override suspend fun writeTo(
          t: T,
          output: OutputStream,
        ) {
          output.write(JSON.encodeToString(serializer, t).toByteArray(Charsets.UTF_8))
        }
      },
      scope = storeScope,
      produceFile = { File(runDirectory, name) },
    )
  }

  private data class RecordedRequest(
    val method: String,
    val path: String,
    val ifMatch: String?,
    val status: Int,
  )

  private class ControlledDavServer(private val directory: File) {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val baseUrl = "http://127.0.0.1:${listener.localPort}/dav"
    private val backup = File(directory, WebDavBackup.FILE_NAME)
    private val sentinel = File(backup, "keep.audio")
    private val unselected = File(directory, "unselected.json")
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    @Volatile var replaceOnDelete = false

    @Volatile var failedResourceType = false

    @Volatile var replacementOccurred = false
      private set

    @Volatile private var entityTag = "\"file-v1\""

    @Volatile private var stopped = false

    @Volatile private var failure: Throwable? = null
    var backupBytes: ByteArray
      get() = backup.readBytes()
      set(value) {
        backup.writeBytes(value)
      }
    val sentinelExists: Boolean get() = sentinel.isFile
    val unselectedExists: Boolean get() = unselected.isFile
    val backupExists: Boolean get() = backup.exists()

    init {
      check(directory.mkdirs())
      backup.writeText("""{"version":3,"createdAt":"2026-12-07T00:00:00Z","books":[]}""")
      unselected.writeText("unselected sentinel")
    }

    private val worker = thread(name = "backup-controlled-dav", isDaemon = true) {
      try {
        while (!stopped) {
          listener.accept().use { socket ->
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return@use
            val parts = requestLine.split(' ')
            check(parts.size >= 2) { "Invalid HTTP request line" }
            val headers = linkedMapOf<String, String>()
            while (true) {
              val line = readLine(input) ?: error("Incomplete request headers")
              if (line.isEmpty()) break
              val colon = line.indexOf(':')
              check(colon > 0)
              headers[line.substring(0, colon).lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            check(length in 0..MAX_REQUEST_BYTES)
            repeat(length) { check(input.read() >= 0) }
            val response = synchronized(this) { respond(parts[0], parts[1], headers) }
            requests += RecordedRequest(parts[0], parts[1], headers["if-match"], response.status)
            val output = socket.getOutputStream()
            val head = "HTTP/1.1 ${response.status} ${response.reason}\r\nContent-Type: ${response.contentType}\r\nContent-Length: ${response.body.size}\r\nConnection: close\r\n${response.extraHeaders}\r\n"
            output.write(head.toByteArray(Charsets.US_ASCII))
            output.write(response.body)
            output.flush()
          }
        }
      } catch (error: Throwable) {
        if (!(stopped && error is SocketException)) failure = error
      }
    }

    @Synchronized
    fun replaceWithCollection() {
      check(backup.isFile)
      check(backup.delete())
      check(backup.mkdir())
      sentinel.writeText("replacement collection sentinel")
      entityTag = "\"collection-v2\""
      replacementOccurred = true
    }

    private fun respond(
      method: String,
      path: String,
      headers: Map<String, String>,
    ): HttpResponse {
      val selectedPath = "/dav/backups/${WebDavBackup.FILE_NAME}"
      return when {
        method == "PROPFIND" && path == "/dav/backups/" -> HttpResponse(207, "Multi-Status", listing().toByteArray(), "application/xml")
        method == "GET" && path == selectedPath && backup.isFile -> HttpResponse(
          200,
          "OK",
          backupBytes,
          "application/json",
          "ETag: $entityTag\r\n",
        )
        method == "DELETE" && path == selectedPath -> {
          if (replaceOnDelete) {
            replaceOnDelete = false
            replaceWithCollection()
          }
          val expected = headers["if-match"]
          if (expected != null && expected != entityTag) {
            HttpResponse(412, "Precondition Failed")
          } else {
            check(backup.canonicalFile.parentFile == directory.canonicalFile && backup.name == WebDavBackup.FILE_NAME)
            val deleted = backup.deleteRecursively()
            check(deleted) { "Controlled DAV could not delete its exact fixture resource" }
            HttpResponse(204, "No Content")
          }
        }
        else -> HttpResponse(404, "Not Found")
      }
    }

    private fun listing(): String {
      val resourceType = if (failedResourceType) {
        "<d:propstat><d:prop><d:resourcetype/></d:prop><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat>" +
          "<d:propstat><d:prop><d:getetag>$entityTag</d:getetag><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
      } else {
        "<d:propstat><d:prop><d:resourcetype/><d:getetag>$entityTag</d:getetag><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>"
      }
      return "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>/dav/backups/${WebDavBackup.FILE_NAME}</d:href>$resourceType</d:response></d:multistatus>"
    }

    fun evidence(): JsonElement = buildJsonObject {
      put("backupExists", backup.exists())
      put("backupIsDirectory", backup.isDirectory)
      put("sentinelExists", sentinelExists)
      put("unselectedExists", unselectedExists)
      put("replacementOccurred", replacementOccurred)
      put("requests", JsonArray(requests.map { JsonPrimitive("${it.method} ${it.path} If-Match=${it.ifMatch} -> ${it.status}") }))
      put("serverFailure", failure?.toString())
    }

    fun assertHealthy() {
      failure?.let { throw AssertionError("Controlled HTTP server failed", it) }
    }

    fun close() {
      stopped = true
      listener.close()
      worker.join(6_000)
      check(!worker.isAlive) { "Controlled DAV worker did not stop" }
    }

    private fun readLine(input: InputStream): String? {
      val bytes = ArrayList<Byte>()
      while (bytes.size < MAX_REQUEST_BYTES) {
        val value = input.read()
        if (value < 0) return if (bytes.isEmpty()) null else error("Unexpected HTTP EOF")
        if (value == '\n'.code) {
          return bytes.toByteArray().toString(Charsets.US_ASCII).removeSuffix("\r")
        }
        bytes += value.toByte()
      }
      error("HTTP line exceeded fixture bound")
    }
  }

  private data class HttpResponse(
    val status: Int,
    val reason: String,
    val body: ByteArray = byteArrayOf(),
    val contentType: String = "text/plain",
    val extraHeaders: String = "",
  )

  private companion object {
    const val VALIDATION_PACKAGE = "app.timbre.audiobook.validation"
    const val DURATION_MS = 119_210L
    const val MAX_REQUEST_BYTES = 64 * 1024
    val JSON = Json {
      encodeDefaults = true
      prettyPrint = true
      ignoreUnknownKeys = true
    }

    fun rowJson(row: BookContent): JsonElement = buildJsonObject {
      put("id", row.id.value)
      put("currentChapter", row.currentChapter.value)
      put("positionInChapter", row.positionInChapter)
      put("lastPlayedAt", row.lastPlayedAt.toString())
      put("playbackSpeed", row.playbackSpeed)
      put("skipSilence", row.skipSilence)
      put("skipIntro", row.skipIntro)
      put("skipOutro", row.skipOutro)
      put("gain", row.gain)
      put("isActive", row.isActive)
    }
  }
}
