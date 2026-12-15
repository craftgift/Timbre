@file:Suppress("ktlint:standard:max-line-length")

package voice.app

import android.app.Application
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import voice.core.extension.ExtensionEngineProvider
import voice.core.extension.ExtensionManager
import voice.core.extension.ExtensionSessionStore
import voice.core.extension.ExtensionStoreFactory
import voice.core.extension.engine.JdrArchive
import voice.core.extension.engine.OkHttpSandboxHttp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class ExtensionDeviceFixtures(private val caseId: String) : Closeable {
  private val target: Context = ApplicationProvider.getApplicationContext()
  private val servers = mutableListOf<MockWebServer>()
  private val client = OkHttpClient()
  private val eventLock = Any()
  private val temporaryParent: File
  val caseDirectory: File
  private val evidenceDirectory: File
  val application: Application
  val manager: ExtensionManager
  val session: ExtensionSessionStore
  val registryFile: File
    get() = File(application.filesDir, "datastore/extensionPackages")

  init {
    assertEquals(VALIDATION_APP_ID, target.packageName, "Never run extension regression fixtures in the user application")
    require(caseId.matches(Regex("[a-zA-Z0-9_-]+")))
    temporaryParent = target.cacheDir.canonicalFile
    caseDirectory = File(temporaryParent, "extension-regression-$caseId-${UUID.randomUUID()}")
    assertTrue(caseDirectory.mkdirs())
    assertEquals(temporaryParent, caseDirectory.canonicalFile.parentFile)
    val files = File(caseDirectory, "files").also { assertTrue(it.mkdirs()) }
    application = object : Application() {
      override fun getFilesDir(): File = files
      override fun getApplicationContext(): Context = this
    }
    val constructor = ExtensionStoreFactory::class.java.getDeclaredConstructor(Application::class.java)
    constructor.isAccessible = true
    val factory = constructor.newInstance(application)
    manager = ExtensionManager(application, factory)
    session = ExtensionSessionStore::class.java.getDeclaredConstructor(ExtensionStoreFactory::class.java)
      .apply { isAccessible = true }.newInstance(factory)
    evidenceDirectory = File(target.filesDir, "audit-evidence/extension/${caseDirectory.name}")
    assertTrue(evidenceDirectory.mkdirs())
    assertTrue(evidenceDirectory.canonicalFile.toPath().startsWith(target.filesDir.canonicalFile.toPath()))
    record(
      "setup",
      "kind=Android component instrumentation; app=${target.packageName}; uid=${Process.myUid()}; case=${caseDirectory.canonicalPath}; evidence=${evidenceDirectory.canonicalPath}",
    )
  }

  fun archive(
    name: String,
    packageId: String,
    sourceId: String,
    script: String,
    version: String = "1.0.0",
    scriptName: String = "source.js",
    payloads: List<Pair<String, Int>> = emptyList(),
  ): ByteArray {
    val manifest = """{"id":"$packageId","name":"$caseId","version":"$version","sources":[{"id":"$sourceId","name":"$caseId","script":"$scriptName"}]}"""
    val output = ByteArrayOutputStream()
    ZipOutputStream(output).use { zip ->
      fun text(
        path: String,
        value: String,
      ) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
      }
      text("manifest.json", manifest)
      text(scriptName, script)
      val chunk = ByteArray(64 * 1024) { 'x'.code.toByte() }
      payloads.forEach { (path, size) ->
        zip.putNextEntry(ZipEntry(path))
        var remaining = size
        while (remaining > 0) {
          val count = minOf(remaining, chunk.size)
          zip.write(chunk, 0, count)
          remaining -= count
        }
        zip.closeEntry()
      }
      text("tail.txt", "stream-reached-tail")
    }
    return output.toByteArray().also { bytes ->
      assertTrue(bytes.size < JdrArchive.MAX_TOTAL_BYTES)
      save("$name.jdr", bytes)
      save("$name.js", script.toByteArray(Charsets.UTF_8))
    }
  }

  fun inspectPayloads(
    name: String,
    bytes: ByteArray,
  ): Map<String, Long> {
    val sizes = linkedMapOf<String, Long>()
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
      val chunk = ByteArray(64 * 1024)
      var entry = zip.nextEntry
      while (entry != null) {
        var count = 0L
        while (true) {
          val read = zip.read(chunk)
          if (read < 0) break
          count += read
          check(count <= 40L * MIB) { "Fixture unexpectedly exceeded its finite input limit" }
        }
        sizes[entry.name] = count
        record("zip-$name", "entry=${entry.name}; isDirectory=${entry.isDirectory}; bytes=$count; crc=${entry.crc}")
        entry = zip.nextEntry
      }
    }
    assertEquals("stream-reached-tail".length.toLong(), sizes["tail.txt"])
    return sizes
  }

  fun server(handler: (RecordedRequest) -> MockResponse): MockWebServer {
    val server = MockWebServer()
    server.dispatcher = object : Dispatcher() {
      override fun dispatch(request: RecordedRequest): MockResponse {
        val response = handler(request)
        record(
          "http-wire",
          "request=${request.requestLine}\n${request.headers}body=${request.body?.utf8()}\nbodySha256=${sha256(
            request.body?.toByteArray() ?: ByteArray(0),
          )}\nresponseCode=${response.code}\nresponseHeaders=${response.headers}",
        )
        return response
      }
    }
    server.start(InetAddress.getByName("127.0.0.1"), 0)
    servers += server
    record("server", "url=${server.url("/")}; scope=device-loopback; transport=real-OkHttp")
    return server
  }

  suspend fun install(bytes: ByteArray) {
    val manifest = manager.install(bytes)
    record("installed", "packageId=${manifest.id}; version=${manifest.version}; scripts=${manifest.sources.map { it.script }}")
  }

  suspend fun bridge(
    method: String,
    url: String,
    options: String,
  ): String {
    val response = OkHttpSandboxHttp(client).request(method, url, options)
    record("bridge", "method=$method; url=$url; options=$options; response=$response")
    return response
  }

  suspend fun invokeSource(sourceId: String): String {
    val provider = ExtensionEngineProvider(manager, session)
    return provider.useEngine(sourceId) { engine ->
      try {
        engine.invoke("search", "{}", 10_000).also { record("android-quickjs", "source=$sourceId; response=$it") }
      } finally {
        engine.close()
      }
    }
  }

  fun snapshot(
    name: String,
    packageId: String,
  ) {
    val live = manager.packageDir(packageId)
    val backup = File(live.parentFile, ".$packageId.backup")
    val staging = File(live.parentFile, ".$packageId.staging")
    val registry = if (registryFile.isFile) registryFile.readText() else "MISSING"
    record(
      name,
      "registry=$registry; registrySha256=${if (registryFile.isFile) {
        sha256(
          registryFile.readBytes(),
        )
      } else {
        "MISSING"
      }}; liveFiles=${live.list()?.sorted()}; backupExists=${backup.exists()}; stagingExists=${staging.exists()}; diskManifest=${File(
        live,
        "manifest.json",
      ).takeIf {
        it.isFile
      }?.readText()}",
    )
  }

  fun record(
    name: String,
    detail: String,
  ) {
    synchronized(eventLock) {
      val line = "t=${SystemClock.elapsedRealtimeNanos()} case=$caseId event=$name\n$detail\n"
      File(evidenceDirectory, "events.txt").appendText(line)
      Log.i("ExtensionRegression", line)
    }
  }

  private fun save(
    name: String,
    bytes: ByteArray,
  ) {
    require(name.matches(Regex("[a-zA-Z0-9_.-]+")))
    File(evidenceDirectory, name).writeBytes(bytes)
    record("input", "file=$name; bytes=${bytes.size}; sha256=${sha256(bytes)}")
  }

  override fun close() {
    servers.forEach { it.close() }
    client.dispatcher.executorService.shutdown()
    client.connectionPool.evictAll()
    assertEquals(VALIDATION_APP_ID, target.packageName)
    assertEquals(temporaryParent, caseDirectory.canonicalFile.parentFile)
    assertTrue(caseDirectory.name.startsWith("extension-regression-$caseId-"))
    record("cleanup", "deleting only ${caseDirectory.canonicalPath}; evidence preserved")
    assertTrue(caseDirectory.deleteRecursively())
  }

  companion object {
    const val VALIDATION_APP_ID = "app.timbre.audiobook.validation"
    const val MIB = 1024 * 1024
    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
      .joinToString("") { "%02x".format(it) }

    fun fixedSearch(
      sourceId: String,
      title: String,
    ): String = "registerSource({id:'$sourceId',async search(){return [{id:'control',bookTitle:'$title'}]}});"

    fun quoted(value: String): String = Json.encodeToString(kotlinx.serialization.serializer<String>(), value)
  }
}
