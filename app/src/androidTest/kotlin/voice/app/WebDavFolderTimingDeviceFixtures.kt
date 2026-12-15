@file:Suppress("ktlint:standard:max-line-length")

package voice.app

import android.app.Application
import android.net.Uri
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import voice.app.di.AppGraph
import voice.core.common.DispatcherProvider
import voice.core.common.rootGraph
import voice.core.data.BookId
import voice.core.data.backup.BookImportState
import voice.core.webdav.WebDavBackupLocation
import voice.core.webdav.WebDavBackupService
import voice.core.webdav.WebDavBackupTarget
import voice.core.webdav.WebDavClient
import voice.core.webdav.WebDavCredentialResolver
import voice.core.webdav.WebDavLibrary
import voice.features.webdav.WebDavBackupFolderGraph
import voice.features.webdav.WebDavBackupFolderViewModel
import voice.features.webdav.WebDavBackupFolderViewState
import voice.navigation.NavigationCommand
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class WebDavFolderTimingDeviceFixtures private constructor(private val application: Application) {
  private var serialLeaseHeld = true
  private var owner: WebDavUiTimingDeviceFixtures? = null
  private var parentGraph: Any? = null
  private var installedGraph: Any? = null
  private var uiUnmounted = false
  private var graphRestored = false
  private lateinit var evidence: File
  private lateinit var targetFile: File
  private lateinit var client: WebDavClient
  private lateinit var library: WebDavLibrary
  private lateinit var modelJob: Job
  lateinit var model: WebDavBackupFolderViewModel
    private set
  lateinit var backup: WebDavBackupService
    private set
  lateinit var targets: TargetStore
    private set
  lateinit var initialRoot: ReplyGate
    private set
  lateinit var serverId: String
    private set
  lateinit var rootUrl: String
    private set
  lateinit var rootPath: String
    private set
  lateinit var serverName: String
    private set
  val subUrl: String get() = "$rootUrl/sub"
  val subPath: String get() = "$rootPath/sub"
  val slowPath: String get() = "$subPath/slow-child"
  private val gates = CopyOnWriteArrayList<ReplyGate>()
  private val routes = ConcurrentHashMap<String, ConcurrentLinkedQueue<ReplyGate>>()
  private val requests = CopyOnWriteArrayList<JSONObject>()
  private val preparations = CopyOnWriteArrayList<JSONObject>()
  private val saveGates = CopyOnWriteArrayList<SaveGate>()
  private val navigation = CopyOnWriteArrayList<NavigationCommand>()
  private val invalidRequests = AtomicInteger()
  private val serializerWrites = AtomicInteger()
  private var seedWrites = 0
  private val runLabel = InstrumentationRegistry.getArguments().getString("setRunLabel").orEmpty()
  private val lifecycle = BookshelfDeletionDeviceLifecycle(record = { report ->
    if (::evidence.isInitialized) {
      val result = JSONObject().put("state", report.state.name).put("jobs", JSONObject(report.jobs))
        .put("paths", JSONObject(report.paths)).put("unknownOwners", JSONArray(report.unknownOwners))
        .put("checks", JSONObject(report.checks)).put("releases", JSONObject(report.releases))
        .put("errors", JSONArray(report.errors)).put("uiUnmounted", uiUnmounted).put("graphRestored", graphRestored)
        .put("runLabel", runLabel).put("gates", JSONArray(gates.map { it.details() }))
        .put("borrowedOwnerReport", "../lifecycle.json")
      File(evidence, "lifecycle.json").writeText(result.toString(2))
    }
  })

  private fun initialize() {
    check(application.packageName == WEBDAV_TIMING_PACKAGE)
    val isolated = lifecycle.construct("borrowed owner construction") { WebDavUiTimingDeviceFixtures.create(application) }
    owner = isolated
    evidence = File(isolated.root, "backup-folder").apply { check(mkdirs()) }
    lifecycle.retainPath("evidence", evidence.absolutePath)
    parentGraph = rootGraph
    lifecycle.construct("borrowed jobs inspection") {
      @Suppress("UNCHECKED_CAST")
      val borrowedJobs = field(isolated, "jobs") as List<Job>
      borrowedJobs.forEachIndexed { index, job -> lifecycle.ownJob("borrowed-$index", job) }
    }
    lifecycle.checkBeforeRelease("Compose unmounted") { check(uiUnmounted) }
    lifecycle.checkBeforeRelease("nested graph restored") { check(graphRestored && rootGraph === parentGraph) }
    lifecycle.checkBeforeRelease("no expired HTTP gate") { check(gates.none { it.timedOut }) }
    lifecycle.checkBeforeRelease("borrowed owner known") { check(fieldOrNull(isolated, "unknownOwner") == null) }
    lifecycle.releaseAfterStop("borrowed owner closes dependencies once") { isolated.close() }
    lifecycle.onStop("release held responses and target saves") {
      gates.forEach { it.release() }
      saveGates.forEach { it.release(fail = true) }
    }
    client = field(isolated, "client") as WebDavClient
    val http = field(isolated, "server") as MockWebServer
    library = field(isolated.model, "webDavLibrary") as WebDavLibrary
    val books = isolated.books
    val navigator = field(isolated.model, "navigator") as Navigator
    rootUrl = isolated.configuration("base").url.trimEnd('/')
    rootPath = checkNotNull(Uri.parse(rootUrl).path)
    serverName = "Folder validation ${isolated.runId}"
    http.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.trimEnd('/')
        val scoped = path == rootPath || path.startsWith("$rootPath/")
        val authenticated = request.headers["Authorization"] == client.basicAuth(isolated.username, isolated.password)
        val gate = routes[path]?.poll()
        requests += JSONObject().put("path", path).put("method", request.method).put("withinConfiguredRoot", scoped)
          .put("syntheticAuthorizationMatches", authenticated).put("plannedStatus", gate?.status ?: JSONObject.NULL)
        if (!scoped || !authenticated || request.method != "PROPFIND" || gate == null) {
          val _ = invalidRequests.incrementAndGet()
          return MockResponse.Builder().code(403).build()
        }
        val _ = gate.requests.incrementAndGet()
        gate.arrived.countDown()
        try {
          if (!gate.released.await(20, TimeUnit.SECONDS)) {
            gate.timedOut = true
            return MockResponse.Builder().code(503).build()
          }
          return if (gate.status == 207) {
            MockResponse.Builder().code(207).setHeader("Content-Type", "application/xml")
              .body(multistatus(path, gate.entries)).build()
          } else {
            MockResponse.Builder().code(gate.status).build()
          }
        } finally {
          gate.dispatcherReturned.countDown()
        }
      }
    }
    runBlocking(Dispatchers.IO) {
      library.saveServer(serverName, rootUrl, isolated.username, isolated.password, false)
      serverId = library.servers().first().single().id
      check(books.all().isEmpty())
    }
    val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lifecycle.ownJob("target DataStore scope", checkNotNull(storeScope.coroutineContext[Job]))
    targetFile = File(evidence, "backup-target-${UUID.randomUUID()}.json")
    lifecycle.retainPath("target DataStore", targetFile.absolutePath)
    val disk = lifecycle.construct("target DataStore") {
      DataStoreFactory.create(
        serializer = object : Serializer<WebDavBackupTarget> {
          override val defaultValue = WebDavBackupTarget()
          override suspend fun readFrom(input: InputStream): WebDavBackupTarget =
            Json.decodeFromString(WebDavBackupTarget.serializer(), input.readBytes().decodeToString())
          override suspend fun writeTo(
            t: WebDavBackupTarget,
            output: OutputStream,
          ) {
            output.write(Json.encodeToString(WebDavBackupTarget.serializer(), t).toByteArray())
            val _ = serializerWrites.incrementAndGet()
          }
        },
        scope = storeScope,
        produceFile = { targetFile },
      )
    }
    runBlocking(Dispatchers.IO) {
      val _ = disk.updateData { it.copy(label = "folder-draft-baseline", deviceId = UUID.randomUUID().toString()) }
    }
    seedWrites = serializerWrites.get()
    check(seedWrites == 1)
    targets = TargetStore(disk)
    backup = WebDavBackupService(
      client,
      field(library, "resolver") as WebDavCredentialResolver,
      books,
      field(books, "chapterRepo") as voice.core.data.repo.ChapterRepo,
      object : BookImportState {
        override fun chapterTotals(): Map<BookId, Int> = error("Folder picker must not run backup/import")
      },
      isolated.saves,
      targets,
      emptySet(),
      emptySet(),
      emptySet(),
      emptySet(),
    )
    check(readTarget() == readTargetFile())
    check(location() == null)
    val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lifecycle.ownJob("navigation observer scope", checkNotNull(observerScope.coroutineContext[Job]))
    val _ = observerScope.launch(start = CoroutineStart.UNDISPATCHED) {
      navigator.navigationCommands.collect { navigation += it }
    }
    initialRoot = enqueue(rootPath, entries = rootEntries(), hold = true)
    model = lifecycle.construct("folder VM") {
      WebDavBackupFolderViewModel(library, backup, DispatcherProvider(), navigator, Origin.Default).also {
        modelJob = lifecycle.ownScope("folder VM scope", it)
      }
    }
    val bridge = object : AppGraph by (checkNotNull(parentGraph) as AppGraph), WebDavBackupFolderGraph {
      override val webDavBackupFolderViewModelFactory = object : WebDavBackupFolderViewModel.Factory {
        override fun create(origin: Origin): WebDavBackupFolderViewModel {
          check(origin == Origin.Default)
          return model
        }
      }
    }
    installedGraph = bridge
    rootGraph = bridge
  }

  fun rootEntries(current: Boolean = false): List<Entry> = listOf(Entry("sub", subPath)) +
    if (current) listOf(Entry("parent-current", "$rootPath/parent-current")) else emptyList()
  fun subEntries(): List<Entry> = listOf(Entry("slow-child", slowPath))
  fun obsoleteEntries(): List<Entry> = listOf(Entry("obsolete", "$slowPath/obsolete"))
  fun enqueue(
    path: String,
    status: Int = 207,
    entries: List<Entry> = emptyList(),
    hold: Boolean = false,
  ): ReplyGate {
    check(path == rootPath || path.startsWith("$rootPath/"))
    val gate = ReplyGate(status, entries)
    gates += gate
    if (!hold) gate.release()
    val _ = routes.computeIfAbsent(path) { ConcurrentLinkedQueue() }.add(gate)
    return gate
  }
  fun saveGate(): SaveGate = SaveGate().also {
    saveGates += it
    targets.arm(it)
  }
  fun invalidateOnlyThisServerListingCache() {
    client.invalidateListingsForServer(serverId)
    preparations += JSONObject().put("action", "invalidateListingsForServer").put("serverId", serverId)
      .put("atEpochMillis", System.currentTimeMillis())
  }

  @Suppress("UNCHECKED_CAST")
  fun state(): WebDavBackupFolderViewState = (field(model, "state") as MutableStateFlow<WebDavBackupFolderViewState>).value
  fun currentLoadJob(): Job = field(model, "loadJob") as Job
  fun retainActiveLoadForGenerationProbe(expected: Job) {
    check(expected.isActive && !expected.isCancelled)
    check(modelJob.children.any { it === expected }) { "Old load must remain owned by the folder VM scope" }
    val loadField = model.javaClass.getDeclaredField("loadJob").apply { isAccessible = true }
    check(loadField.get(model) === expected) { "Only the expected pending load may be detached from the cancellation reference" }
    loadField.set(model, null)
    check(loadField.get(model) == null)
    preparations += JSONObject().put("action", "reflection-clear-loadJob-for-active-generation-probe")
      .put("field", "loadJob").put("expectedReferenceMatched", true).put("oldLoadRemainsScopeChild", true)
      .put("atEpochMillis", System.currentTimeMillis())
  }
  fun operationsDone(): Boolean = modelJob.children.none { !it.isCompleted }
  fun backEvents(): Int = navigation.count { it == NavigationCommand.GoBack }
  fun allNavigation(): List<NavigationCommand> = navigation.toList()
  fun writesAfterSeed(): Int = serializerWrites.get() - seedWrites
  fun readTarget(): WebDavBackupTarget = runBlocking(Dispatchers.IO) { targets.data.first() }
  fun readTargetFile(): WebDavBackupTarget = Json.decodeFromString(WebDavBackupTarget.serializer(), targetFile.readText())
  fun location(): WebDavBackupLocation? = runBlocking(Dispatchers.IO) { backup.currentLocation() }
  fun requestPaths(): List<String> = requests.map { it.getString("path") }
  fun assertFixtureHealthy() {
    check(invalidRequests.get() == 0) { "Unexpected HTTP request: $requests" }
    check(gates.none { it.timedOut }) { "20-second server gate expiry is fixture failure" }
    checkNotNull(owner).assertNoPlaybackBooks()
    check(checkNotNull(owner).saves.calls.get() == 1 && checkNotNull(owner).saves.commits.get() == 1)
    check(navigation.all { it == NavigationCommand.GoBack })
  }
  fun record(
    case: String,
    values: Map<String, Any>,
    activeGenerationProbe: Boolean = false,
  ) {
    assertFixtureHealthy()
    check(readTarget() == readTargetFile())
    val current = state()
    val result = JSONObject().put("case", case).put("runId", checkNotNull(owner).runId).put("runLabel", runLabel)
      .put("atEpochMillis", System.currentTimeMillis()).put("package", application.packageName)
      .put("serverId", serverId).put("path", current.path).put("loading", current.loading)
      .put("error", current.error?.name ?: JSONObject.NULL).put("entries", JSONArray(current.entries.map { it.name }))
      .put("targetUpdateCalls", targets.calls.get()).put("targetCompletedUpdates", targets.commits.get())
      .put("serializerWriteToAfterSeed", writesAfterSeed()).put("serializerSeedWriteTo", seedWrites)
      .put("targetReadBack", JSONObject(Json.encodeToString(WebDavBackupTarget.serializer(), readTarget())))
      .put("targetFile", targetFile.absolutePath).put("navigationEvents", JSONArray(navigation.map { it.toString() }))
      .put("requests", JSONArray(requests.toList())).put("preparations", JSONArray(preparations.toList()))
      .put("gates", JSONArray(gates.map { it.details() })).put("values", JSONObject(values))
      .put(
        "boundary",
        "Completed updateData + serializer writeTo + normal DataStore/file readback; no physical disk-write count or NavDisplay pop assertion. " +
          if (activeGenerationProbe) {
            "Active-old generation probe: reflection clears only the VM loadJob cancellation reference; old load stays a scope child. " +
              "Normal old-load completion after real uncancelled HTTP supports the VM call-chain inference; no direct catch observation or cancelled-result delivery claim. " +
              "Dispatcher return alone is not VM delivery."
          } else {
            "UI05 cancellation cases only active cancellation; no stale cancelled Call result delivery."
          },
      )
    File(evidence, "$case.json").writeText(result.toString(2))
  }

  fun close(
    uiUnmounted: Boolean,
    bodyFailure: Throwable? = null,
  ) {
    this.uiUnmounted = uiUnmounted
    var graphFailure: Throwable? = null
    try {
      val installed = installedGraph
      check(installed == null || rootGraph === installed) { "Graph conflict: retain dependencies" }
      if (installed != null) {
        rootGraph = checkNotNull(parentGraph)
        installedGraph = null
      }
      graphRestored = true
    } catch (failure: Throwable) {
      graphFailure = failure
    }
    try {
      if (bodyFailure != null && graphFailure != null) bodyFailure.addSuppressed(graphFailure)
      runBlocking { lifecycle.close(bodyFailure = bodyFailure ?: graphFailure) }
    } finally {
      // Unsafe retention also keeps this candidate's serial lease; other graph suites must be run serially by the lead.
      if (lifecycle.state == BookshelfDeletionDeviceLifecycle.State.Released && serialLeaseHeld) {
        serialLeaseHeld = false
        serialLease.release()
      }
    }
  }

  data class Entry(
    val name: String,
    val path: String,
  )
  class ReplyGate(
    val status: Int,
    val entries: List<Entry>,
  ) {
    val arrived = CountDownLatch(1)
    val released = CountDownLatch(1)
    val dispatcherReturned = CountDownLatch(1)
    val requests = AtomicInteger()

    @Volatile var timedOut = false
    fun release() {
      released.countDown()
    }
    fun details(): JSONObject = JSONObject().put("plannedStatus", status).put("requests", requests.get())
      .put("arrived", arrived.count == 0L).put("dispatcherReturned", dispatcherReturned.count == 0L).put("timedOut", timedOut)
  }
  class SaveGate {
    val entered = CompletableDeferred<Unit>()
    private val released = CompletableDeferred<Boolean>()
    fun release(fail: Boolean = false) {
      val _ = released.complete(fail)
    }
    suspend fun await() {
      if (released.await()) throw IOException("Synthetic folder target save failure during teardown")
    }
  }
  class TargetStore(private val delegate: DataStore<WebDavBackupTarget>) : DataStore<WebDavBackupTarget> {
    private var next: SaveGate? = null
    val calls = AtomicInteger()
    val commits = AtomicInteger()
    override val data: Flow<WebDavBackupTarget> = delegate.data

    @Synchronized fun arm(gate: SaveGate) {
      check(next == null)
      next = gate
    }

    @Synchronized private fun take(): SaveGate? = next.also { next = null }
    override suspend fun updateData(transform: suspend (WebDavBackupTarget) -> WebDavBackupTarget): WebDavBackupTarget {
      val _ = calls.incrementAndGet()
      take()?.let { gate ->
        val _ = gate.entered.complete(Unit)
        gate.await()
      }
      val updated = delegate.updateData(transform)
      val _ = commits.incrementAndGet()
      return updated
    }
  }
  companion object {
    private val serialLease = java.util.concurrent.Semaphore(1)
    fun create(application: Application): WebDavFolderTimingDeviceFixtures {
      check(application.packageName == WEBDAV_TIMING_PACKAGE)
      check(serialLease.tryAcquire()) { "Another folder fixture is active or retained unsafe" }
      val fixture = WebDavFolderTimingDeviceFixtures(application)
      try {
        fixture.initialize()
        return fixture
      } catch (failure: Throwable) {
        try {
          fixture.close(uiUnmounted = true, bodyFailure = failure)
        } catch (cleanup: Throwable) {
          if (cleanup !== failure) failure.addSuppressed(cleanup)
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
    private fun multistatus(
      path: String,
      entries: List<Entry>,
    ): String {
      fun response(
        name: String,
        href: String,
      ): String =
        """<d:response><d:href>$href/</d:href><d:propstat><d:prop><d:displayname>$name</d:displayname><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
      return "<d:multistatus xmlns:d=\"DAV:\">" + response("self", path) +
        entries.joinToString("") { response(it.name, it.path) } + "</d:multistatus>"
    }
  }
}
