package voice.app

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import voice.app.di.AppGraph
import voice.core.common.DispatcherProvider
import voice.core.common.RemoteLibraryMutationGate
import voice.core.common.rootGraph
import voice.core.data.BookId
import voice.core.data.folders.ShelfFolderImporter
import voice.core.data.repo.BookContentRepoImpl
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookRepositoryImpl
import voice.core.data.repo.ChapterRepoImpl
import voice.core.data.repo.RemoteUrlMigrationImpl
import voice.core.data.repo.internals.AppDb
import voice.core.webdav.KeystoreWebDavSecrets
import voice.core.webdav.WebDavBookSource
import voice.core.webdav.WebDavClient
import voice.core.webdav.WebDavCredentialResolver
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavServer
import voice.features.webdav.WebDavServerDialog
import voice.features.webdav.WebDavServersGraph
import voice.features.webdav.WebDavServersViewModel
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal const val WEBDAV_TIMING_PACKAGE = "app.timbre.audiobook.validation"

/** Owns validation data; the production Screen, VM, Library and HTTP client remain real. */
internal class WebDavUiTimingDeviceFixtures private constructor(private val owner: Application) : AutoCloseable {
  val runId: String = UUID.randomUUID().toString()
  val root = File(owner.filesDir, "validation-evidence/webdav-ui-timing/$runId")
  private val jobs = mutableListOf<Job>()
  private var unknownOwner: String? = null
  private val previousGraph = rootGraph
  private var bridge: Any? = null
  private var server: MockWebServer? = null
  private var database: AppDb? = null
  private val probes = ConcurrentHashMap<String, ProbeGate>()
  private val probeRequests = CopyOnWriteArrayList<JSONObject>()
  private val saveGates = CopyOnWriteArrayList<SaveGate>()
  private lateinit var serverFile: File
  lateinit var books: BookRepository
    private set
  lateinit var playback: voice.core.webdav.WebDavPlayback
    private set
  lateinit var saves: SaveTimingStore
    private set
  lateinit var model: WebDavServersViewModel
    private set
  private val modelJob: Job get() = job(model)
  val username: String = "ui-timing-reader"
  val password: String = "UiTiming_Validation_42"
  private val client = WebDavClient()

  private fun initialize() {
    check(owner.packageName == WEBDAV_TIMING_PACKAGE)
    check(root.mkdirs())
    val application = TimingApplication(owner, root)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    jobs += checkNotNull(scope.coroutineContext[Job])
    serverFile = File(application.filesDir, "servers.json")
    val serializer = ListSerializer(WebDavServer.serializer())
    val diskServers = DataStoreFactory.create(
      serializer = object : Serializer<List<WebDavServer>> {
        override val defaultValue: List<WebDavServer> = emptyList()
        override suspend fun readFrom(input: InputStream): List<WebDavServer> =
          Json.decodeFromString(serializer, input.readBytes().decodeToString())
        override suspend fun writeTo(
          t: List<WebDavServer>,
          output: OutputStream,
        ) {
          output.write(Json.encodeToString(serializer, t).toByteArray())
        }
      },
      scope = scope,
      produceFile = { serverFile },
    )
    saves = SaveTimingStore(diskServers)
    val sources = TimingStore<List<WebDavBookSource>>(emptyList())
    val current = TimingStore<BookId?>(null)
    val secrets = KeystoreWebDavSecrets()
    val resolver = WebDavCredentialResolver(saves, secrets, scope)
    val db = Room.inMemoryDatabaseBuilder(owner, AppDb::class.java).build()
    database = db
    val contents = BookContentRepoImpl(db.bookContentDao())
    val chapters = ChapterRepoImpl(db.chapterDao())
    books = BookRepositoryImpl(chapters, contents)
    // New-server saves never use shelf import/migration; fail if the fixture expands into that path.
    val shelf = object : ShelfFolderImporter {
      override suspend fun importBooks(
        folderName: String,
        bookIds: Collection<BookId>,
        registerSource: suspend () -> Unit,
      ): Unit = error("UI02/03 must not import books")
      override suspend fun forgetBooks(bookIds: Collection<BookId>): Unit = error("UI02/03 must not remove shelf books")
      override suspend fun migrateRemoteUrls(
        oldPrefix: String,
        newPrefix: String,
      ): Unit = error("UI02/03 must not retarget existing servers")
    }
    val migration = RemoteUrlMigrationImpl(db, books, shelf)
    val library = construct(
      WebDavLibrary::class.java,
      saves, sources, secrets, client, resolver, migration, current, RemoteLibraryMutationGate(),
    )
    val bookmarks = construct(voice.core.data.repo.BookmarkRepoImpl::class.java, db.bookmarkDao(), db)
    playback = voice.core.webdav.WebDavPlayback(library, contents, chapters, bookmarkRepo = bookmarks)
    val navigator = own("navigator") { Navigator() }
    model = own("VM") { WebDavServersViewModel(library, DispatcherProvider(), navigator, Origin.Default) }
    val installed = object : AppGraph by (previousGraph as AppGraph), WebDavServersGraph {
      override val webDavServersViewModelFactory = object : WebDavServersViewModel.Factory {
        override fun create(origin: Origin): WebDavServersViewModel {
          check(origin == Origin.Default)
          return model
        }
      }
    }
    bridge = installed
    rootGraph = installed
    val http = MockWebServer()
    server = http
    http.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val gate = probes[request.url.encodedPath.trimEnd('/')]
        val authenticated = gate != null && request.headers["Authorization"] == client.basicAuth(gate.username, gate.password)
        probeRequests += JSONObject().put("path", request.url.encodedPath).put("method", request.method)
          .put("authorizationMatchesSyntheticCredentials", authenticated)
        if (gate == null || !authenticated || request.method != "PROPFIND") return MockResponse.Builder().code(401).build()
        val _ = gate.requests.incrementAndGet()
        gate.arrived.countDown()
        if (!gate.released.await(20, TimeUnit.SECONDS)) {
          gate.timedOut = true
          return MockResponse.Builder().code(503).build()
        }
        return if (gate.success) {
          MockResponse.Builder().code(207).setHeader("Content-Type", "application/xml").body(
            """<d:multistatus xmlns:d="DAV:"><d:response><d:href>${request.url.encodedPath}/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
          ).build()
        } else {
          MockResponse.Builder().code(401).build()
        }
      }
    }
    http.start()
  }

  private fun <T : Any> own(
    name: String,
    create: () -> T,
  ): T {
    check(unknownOwner == null)
    unknownOwner = name
    val owner = create()
    jobs += job(owner)
    unknownOwner = null
    return owner
  }

  fun configuration(
    name: String,
    changedCredentials: Boolean = false,
  ): Configuration = Configuration(
    "UI timing $name $runId",
    checkNotNull(server).url("/dav/$name").toString(),
    if (changedCredentials) "replacement-reader" else username,
    if (changedCredentials) "Replacement_Validation_52" else password,
  )

  fun probe(config: Configuration): ProbeGate = ProbeGate(config.username, config.password).also {
    check(probes.put(Uri.parse(config.url).path!!.trimEnd('/'), it) == null)
  }

  fun saveGate(): SaveGate = SaveGate().also {
    saveGates += it
    saves.arm(it)
  }
  fun pendingOperation(): Job = modelJob.children.single { it.isActive }
  fun operationsDone(): Boolean = modelJob.children.none { !it.isCompleted }

  @Suppress("UNCHECKED_CAST")
  fun dialog(): WebDavServerDialog? = (field(model, "dialog") as MutableStateFlow<WebDavServerDialog?>).value

  fun assertNoPlaybackBooks(): Unit = runBlocking(Dispatchers.IO) { check(books.all().isEmpty()) }
  fun persisted(): List<WebDavServer> = Json.decodeFromString(ListSerializer(WebDavServer.serializer()), serverFile.readText())

  fun record(
    case: String,
    values: Map<String, Any>,
  ) {
    val evidence = JSONObject().put("case", case).put("runId", runId).put("package", owner.packageName)
      .put("runLabel", InstrumentationRegistry.getArguments().getString("setRunLabel").orEmpty())
      .put("atEpochMillis", System.currentTimeMillis())
      .put("level", "device Compose + production VM/Library + loopback HTTP + gated real DataStore")
      .put("values", JSONObject(values)).put("saveCalls", saves.calls.get()).put("saveCommits", saves.commits.get())
      .put("probeRequests", JSONArray(probeRequests.toList()))
    File(root, "$case.json").writeText(evidence.toString(2))
    val _ = Log.i("WebDavUiTiming", "$case evidence=${root.absolutePath}")
  }

  override fun close() {
    val lifecycle = JSONObject().put("runId", runId).put("package", owner.packageName)
      .put("runLabel", InstrumentationRegistry.getArguments().getString("setRunLabel").orEmpty())
      .put("startedAtEpochMillis", System.currentTimeMillis()).put("passed", false)
      .put("serverClosed", false).put("databaseClosed", false)
    try {
      val graphMatches = bridge == null || rootGraph === bridge
      if (bridge != null && graphMatches) {
        rootGraph = previousGraph
        bridge = null
      }
      val _ = lifecycle.put("graphRestored", graphMatches)
      probes.values.forEach { it.release(false) }
      saveGates.forEach { it.release(fail = true) }
      runBlocking {
        jobs.asReversed().forEach { it.cancel() }
        withTimeout(10_000) { jobs.asReversed().forEach { it.cancelAndJoin() } }
      }
      check(jobs.all { it.isCompleted && !it.isActive }) { "All known owners must stop before resources are released" }
      check(graphMatches) { "Another test changed rootGraph while this fixture owned it" }
      check(unknownOwner == null) { "An owner constructor or scope inspection failed: $unknownOwner" }
      val releaseFailures = mutableListOf<Throwable>()
      fun release(
        name: String,
        action: () -> Unit,
      ) {
        try {
          action()
          val _ = lifecycle.put(name, true)
        } catch (failure: Throwable) {
          releaseFailures += failure
          val _ = lifecycle.put(name + "Error", failure.toString())
        }
      }
      release("httpDispatcherStopped") {
        val transportDelegate = field(client, "plainClient" + '$' + "delegate") as Lazy<*>
        if (transportDelegate.isInitialized()) {
          val transport = transportDelegate.value as OkHttpClient
          transport.dispatcher.executorService.shutdown()
          transport.connectionPool.evictAll()
          check(transport.dispatcher.executorService.awaitTermination(10, TimeUnit.SECONDS)) { "Owned HTTP dispatcher did not stop" }
        }
      }
      if (server != null) release("serverClosed") { server?.close() }
      if (database != null) release("databaseClosed") { database?.close() }
      releaseFailures.firstOrNull()?.let { first ->
        releaseFailures.drop(1).forEach(first::addSuppressed)
        throw first
      }
      val _ = lifecycle.put("passed", true)
    } catch (failure: Throwable) {
      val _ = lifecycle.put("failure", failure.toString())
      throw failure
    } finally {
      val _ = lifecycle.put("finishedAtEpochMillis", System.currentTimeMillis())
        .put("unknownOwner", unknownOwner ?: JSONObject.NULL)
        .put(
          "jobs",
          JSONArray(
            jobs.mapIndexed { index, job ->
              JSONObject().put("index", index).put("active", job.isActive)
                .put("cancelled", job.isCancelled).put("completed", job.isCompleted)
            },
          ),
        )
        .put("limits", "Known owners only; one serial close; join timeout is not an overall shutdown deadline")
      if (root.isDirectory) File(root, "lifecycle.json").writeText(lifecycle.toString(2))
    }
    // Retain the UUID directory and evidence. No destructive cleanup or app configuration reset.
  }

  data class Configuration(
    val name: String,
    val url: String,
    val username: String,
    val password: String,
  )

  class ProbeGate(
    val username: String,
    val password: String,
  ) {
    val arrived = CountDownLatch(1)
    val released = CountDownLatch(1)
    val requests = AtomicInteger()

    @Volatile var timedOut: Boolean = false

    @Volatile var success: Boolean = false
      private set
    fun release(success: Boolean) {
      if (released.count == 0L) return
      this.success = success
      released.countDown()
    }
  }

  class SaveGate {
    val entered = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Boolean>()
    fun release(fail: Boolean = false) {
      val _ = release.complete(fail)
    }
  }

  class SaveTimingStore(private val delegate: DataStore<List<WebDavServer>>) : DataStore<List<WebDavServer>> {
    private var nextGate: SaveGate? = null
    val calls = AtomicInteger()
    val commits = AtomicInteger()
    override val data: Flow<List<WebDavServer>> = delegate.data

    @Synchronized fun arm(gate: SaveGate) {
      check(nextGate == null)
      nextGate = gate
    }

    @Synchronized private fun takeGate(): SaveGate? = nextGate.also { nextGate = null }
    override suspend fun updateData(transform: suspend (List<WebDavServer>) -> List<WebDavServer>): List<WebDavServer> {
      val _ = calls.incrementAndGet()
      takeGate()?.let { gate ->
        val _ = gate.entered.complete(Unit)
        if (gate.release.await()) throw IOException("Synthetic UI timing save failure")
      }
      val result = delegate.updateData(transform)
      val _ = commits.incrementAndGet()
      return result
    }
  }

  companion object {
    fun create(owner: Application): WebDavUiTimingDeviceFixtures {
      check(owner.packageName == WEBDAV_TIMING_PACKAGE)
      val fixture = WebDavUiTimingDeviceFixtures(owner)
      try {
        fixture.initialize()
        return fixture
      } catch (failure: Throwable) {
        try {
          fixture.close()
        } catch (cleanup: Throwable) {
          failure.addSuppressed(cleanup)
        }
        throw failure
      }
    }
    private fun fieldOrNull(
      instance: Any,
      name: String,
    ): Any? = instance.javaClass.getDeclaredField(name).run {
      isAccessible = true
      get(instance)
    }
    private fun field(
      instance: Any,
      name: String,
    ): Any = checkNotNull(fieldOrNull(instance, name))
    private fun job(instance: Any): Job = checkNotNull((field(instance, "scope") as CoroutineScope).coroutineContext[Job])
    private fun <T : Any> construct(
      type: Class<T>,
      vararg arguments: Any,
    ): T {
      val constructor = type.declaredConstructors.single { !it.isSynthetic && it.parameterCount == arguments.size }
      constructor.isAccessible = true
      return checkNotNull(type.cast(constructor.newInstance(*arguments)))
    }
  }
}

private class TimingStore<T>(initial: T) : DataStore<T> {
  private val mutex = Mutex()
  private val state = MutableStateFlow(initial)
  override val data: Flow<T> = state
  override suspend fun updateData(transform: suspend (T) -> T): T = mutex.withLock {
    transform(state.value).also { state.value = it }
  }
}

private class TimingApplication(
  owner: Application,
  root: File,
) : Application() {
  private val files = File(root, "files").apply { check(mkdirs()) }
  private val cache = File(root, "cache").apply { check(mkdirs()) }
  init {
    attachBaseContext(owner)
  }
  override fun getApplicationContext(): Context = this
  override fun getFilesDir(): File = files
  override fun getCacheDir(): File = cache
  override fun getDatabasePath(name: String): File = error("UI timing must not open an isolated database")
}
