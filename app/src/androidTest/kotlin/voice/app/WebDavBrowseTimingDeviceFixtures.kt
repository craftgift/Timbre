@file:Suppress("ktlint:standard:max-line-length")

package voice.app

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import voice.app.di.AppGraph
import voice.core.common.DispatcherProvider
import voice.core.common.rootGraph
import voice.core.playback.PlayerController
import voice.core.webdav.WebDavBookSource
import voice.core.webdav.WebDavClient
import voice.core.webdav.WebDavLibrary
import voice.features.webdav.WebDavBrowseGraph
import voice.features.webdav.WebDavBrowseViewModel
import voice.features.webdav.WebDavBrowseViewState
import voice.navigation.Navigator
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Adds browse responses and a nested graph bridge; the existing isolated owner is unchanged. */
internal class WebDavBrowseTimingDeviceFixtures private constructor(private val application: Application) : AutoCloseable {
  private var owner: WebDavUiTimingDeviceFixtures? = null
  private var parentGraph: Any? = null
  private var installedGraph: Any? = null
  private var browserJob: Job? = null
  private var constructingBrowser = false
  private lateinit var client: WebDavClient
  private lateinit var library: WebDavLibrary
  private lateinit var evidence: File
  lateinit var model: WebDavBrowseViewModel
    private set
  lateinit var rootUrl: String
    private set
  lateinit var rootPath: String
    private set
  lateinit var serverId: String
    private set
  val subPath: String get() = "$rootPath/sub"
  val slowPath: String get() = "$subPath/slow-child"
  val subUrl: String get() = "$rootUrl/sub"
  val slowUrl: String get() = "$subUrl/slow-child"
  private val routes = ConcurrentHashMap<String, ConcurrentLinkedQueue<ReplyGate>>()
  private val gates = CopyOnWriteArrayList<ReplyGate>()
  private val requests = CopyOnWriteArrayList<JSONObject>()
  private val preparations = CopyOnWriteArrayList<JSONObject>()
  private val invalidRequests = AtomicInteger()
  private val runLabel = InstrumentationRegistry.getArguments().getString("setRunLabel").orEmpty()
  lateinit var initialRoot: ReplyGate
    private set

  private fun initialize() {
    check(application.packageName == WEBDAV_TIMING_PACKAGE)
    val isolated = WebDavUiTimingDeviceFixtures.create(application)
    owner = isolated
    evidence = File(isolated.root, "browse").apply { check(mkdirs()) }
    parentGraph = rootGraph
    val http = field(isolated, "server") as MockWebServer
    client = field(isolated, "client") as WebDavClient
    library = field(isolated.model, "webDavLibrary") as WebDavLibrary
    val navigator = field(isolated.model, "navigator") as Navigator
    rootUrl = isolated.configuration("base").url.trimEnd('/')
    rootPath = checkNotNull(Uri.parse(rootUrl).path)
    http.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.url.encodedPath.trimEnd('/')
        val scoped = path == rootPath || path.startsWith("$rootPath/")
        val authenticated = request.headers["Authorization"] == client.basicAuth(isolated.username, isolated.password)
        val gate = routes[path]?.poll()
        requests += JSONObject().put("path", path).put("method", request.method).put("withinConfiguredRoot", scoped)
          .put("authorizationMatchesSyntheticCredentials", authenticated).put("plannedStatus", gate?.status ?: JSONObject.NULL)
          .put("atEpochMillis", System.currentTimeMillis())
        if (!scoped || !authenticated || request.method != "PROPFIND" || gate == null) {
          val _ = invalidRequests.incrementAndGet()
          return MockResponse.Builder().code(403).build()
        }
        val _ = gate.requestCount.incrementAndGet()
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
          // Dispatcher return is an attempted response, not proof of delivery to a cancelled Call.
          gate.dispatcherReturned.countDown()
        }
      }
    }
    runBlocking(Dispatchers.IO) {
      library.saveServer("Browse validation ${isolated.runId}", rootUrl, isolated.username, isolated.password, false)
      serverId = library.servers().first().single().id
    }
    initialRoot = enqueue(rootPath, 207, rootEntries(current = false), hold = true)
    constructingBrowser = true
    val template = (field(isolated, "previousGraph") as WebDavBrowseGraph).webDavBrowseViewModelFactory.create(serverId)
    val player = field(template, "player") as PlayerController
    job(template).cancel()
    model = WebDavBrowseViewModel(library, isolated.playback, player, DispatcherProvider(), navigator, serverId)
    browserJob = job(model)
    constructingBrowser = false
    model.start(null)
    val bridge = object : AppGraph by (checkNotNull(parentGraph) as AppGraph), WebDavBrowseGraph {
      override val webDavBrowseViewModelFactory = object : WebDavBrowseViewModel.Factory {
        override fun create(serverId: String): WebDavBrowseViewModel {
          check(serverId == this@WebDavBrowseTimingDeviceFixtures.serverId)
          return model
        }
      }
    }
    installedGraph = bridge
    rootGraph = bridge
  }

  fun rootEntries(current: Boolean): List<Entry> = listOf(Entry("sub", subPath, true)) +
    if (current) listOf(Entry("parent-current.mp3", "$rootPath/parent-current.mp3", false)) else emptyList()

  fun subEntries(): List<Entry> = listOf(Entry("slow-child", slowPath, true))
  fun obsoleteEntries(): List<Entry> = listOf(Entry("obsolete", "$slowPath/obsolete", true))

  fun enqueue(
    path: String,
    status: Int = 207,
    entries: List<Entry> = emptyList(),
    hold: Boolean = false,
  ): ReplyGate {
    check(path == rootPath || path.startsWith("$rootPath/"))
    val gate = ReplyGate(status, entries)
    if (!hold) gate.release()
    gates += gate
    val _ = routes.computeIfAbsent(path) { ConcurrentLinkedQueue() }.add(gate)
    return gate
  }

  fun invalidateOnlyThisServerListingCache() {
    client.invalidateListingsForServer(serverId)
    preparations += JSONObject().put("action", "invalidateListingsForServer").put("serverId", serverId)
      .put("atEpochMillis", System.currentTimeMillis())
  }

  fun currentLoadJob(): Job = field(model, "loadJob") as Job

  fun retainActiveLoadForGenerationProbe(expected: Job) {
    check(expected.isActive && !expected.isCancelled)
    check(checkNotNull(browserJob).children.any { it === expected }) { "Old load must remain owned by the browser scope" }
    val loadField = model.javaClass.getDeclaredField("loadJob").apply { isAccessible = true }
    check(loadField.get(model) === expected) { "Only the expected pending load may be detached from the cancellation reference" }
    loadField.set(model, null)
    check(loadField.get(model) == null)
    preparations += JSONObject().put("action", "reflection-clear-loadJob-for-active-generation-probe")
      .put("field", "loadJob").put("expectedReferenceMatched", true).put("oldLoadRemainsScopeChild", true)
      .put("atEpochMillis", System.currentTimeMillis())
  }

  fun loadsDone(): Boolean = checkNotNull(browserJob).children.none { !it.isCompleted }

  @Suppress("UNCHECKED_CAST")
  fun state(): WebDavBrowseViewState = (field(model, "state") as MutableStateFlow<WebDavBrowseViewState>).value

  fun mappings(): List<WebDavBookSource> = runBlocking(Dispatchers.IO) { library.bookSources().first() }

  fun requestCount(): Int = requests.size
  fun requestPaths(): List<String> = requests.map { it.getString("path") }
  fun assertNetworkScope() {
    check(invalidRequests.get() == 0) { "Unexpected request, credentials or scope violation: $requests" }
  }

  fun record(
    case: String,
    values: Map<String, Any>,
    activeGenerationProbe: Boolean = false,
  ) {
    val isolated = checkNotNull(owner)
    isolated.assertNoPlaybackBooks()
    check(isolated.saves.calls.get() == 1 && isolated.saves.commits.get() == 1) { "Only the isolated server seed may be saved" }
    val current = state()
    val result = JSONObject().put("case", case).put("runId", isolated.runId).put("runLabel", runLabel)
      .put("atEpochMillis", System.currentTimeMillis()).put("package", application.packageName)
      .put("root", rootUrl).put("serverId", serverId).put("path", current.path).put("loading", current.loading)
      .put("error", current.error?.name ?: JSONObject.NULL).put("entries", JSONArray(current.entries.map { it.name }))
      .put("values", JSONObject(values)).put("requests", JSONArray(requests.toList())).put("preparations", JSONArray(preparations.toList()))
      .put(
        "boundary",
        if (activeGenerationProbe) {
          "Active-old generation probe: reflection clears only the VM loadJob cancellation reference; old load stays a scope child. " +
            "Normal old-load completion after real uncancelled HTTP supports the VM call-chain inference; no direct catch observation or cancelled-result delivery claim. " +
            "Dispatcher return alone is not VM delivery."
        } else {
          "Real HTTP cancellation path; dispatcher response attempts are not delivered stale VM results"
        },
      )
    File(evidence, "$case.json").writeText(result.toString(2))
    val _ = Log.i("WebDavBrowseTiming", "$case label=$runLabel evidence=${evidence.absolutePath}")
  }

  // Initialization failure occurs before a Compose screen can use this fixture.
  override fun close(): Unit = close(uiUnmounted = true)

  fun close(uiUnmounted: Boolean) {
    val isolated = owner ?: return
    val report = JSONObject().put("runId", isolated.runId).put("runLabel", runLabel)
      .put("startedAtEpochMillis", System.currentTimeMillis()).put("passed", false).put("borrowedOwnerClosed", false)
      .put("uiUnmounted", uiUnmounted)
    try {
      val graphMatches = installedGraph == null || rootGraph === installedGraph
      if (installedGraph != null && graphMatches) {
        rootGraph = checkNotNull(parentGraph)
        installedGraph = null
      }
      val _ = report.put("browseGraphRestored", graphMatches)
      browserJob?.cancel()
      gates.forEach { it.release() }
      runBlocking { withTimeout(10_000) { browserJob?.cancelAndJoin() } }
      check(browserJob == null || browserJob?.isCompleted == true)
      check(graphMatches && !constructingBrowser) { "Unknown browser owner or graph ownership; retain isolated dependencies" }
      check(uiUnmounted) { "Compose UI unmount was not confirmed; retain isolated owner resources" }
      // The borrowed owner closes the Navigator, resolver/store scopes, client, server and Room.
      isolated.close()
      val _ = report.put("borrowedOwnerClosed", true).put("passed", true)
    } catch (failure: Throwable) {
      val _ = report.put("failure", failure.toString())
      throw failure
    } finally {
      val _ = report.put("finishedAtEpochMillis", System.currentTimeMillis()).put("unknownBrowserOwner", constructingBrowser)
        .put("browserJobActive", browserJob?.isActive ?: JSONObject.NULL)
        .put("browserJobCompleted", browserJob?.isCompleted ?: JSONObject.NULL)
        .put("browserJobCancelled", browserJob?.isCancelled ?: JSONObject.NULL)
        .put("borrowedOwnerLifecycle", "../lifecycle.json")
        .put("gates", JSONArray(gates.map { it.details() }))
      if (::evidence.isInitialized && evidence.isDirectory) File(evidence, "lifecycle.json").writeText(report.toString(2))
    }
  }

  data class Entry(
    val name: String,
    val path: String,
    val directory: Boolean,
  )

  class ReplyGate(
    val status: Int,
    val entries: List<Entry>,
  ) {
    val arrived = CountDownLatch(1)
    val released = CountDownLatch(1)
    val dispatcherReturned = CountDownLatch(1)
    val requestCount = AtomicInteger()

    @Volatile var timedOut: Boolean = false
    fun release() {
      released.countDown()
    }
    fun details(): JSONObject = JSONObject().put("plannedStatus", status).put("requestCount", requestCount.get())
      .put("arrived", arrived.count == 0L).put("dispatcherReturned", dispatcherReturned.count == 0L).put("timedOut", timedOut)
  }

  companion object {
    fun create(application: Application): WebDavBrowseTimingDeviceFixtures {
      check(application.packageName == WEBDAV_TIMING_PACKAGE)
      val fixture = WebDavBrowseTimingDeviceFixtures(application)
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
    private fun field(
      instance: Any,
      name: String,
    ): Any = instance.javaClass.getDeclaredField(name).run {
      isAccessible = true
      checkNotNull(get(instance))
    }
    private fun job(instance: Any): Job = checkNotNull((field(instance, "scope") as CoroutineScope).coroutineContext[Job])
    private fun multistatus(
      path: String,
      entries: List<Entry>,
    ): String {
      fun response(
        name: String,
        href: String,
        directory: Boolean,
      ): String =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop><d:displayname>$name</d:displayname><d:resourcetype>${if (directory) "<d:collection/>" else ""}</d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
      return "<d:multistatus xmlns:d=\"DAV:\">" + response("self", "$path/", true) +
        entries.joinToString("") { response(it.name, it.path + if (it.directory) "/" else "", it.directory) } + "</d:multistatus>"
    }
  }
}
