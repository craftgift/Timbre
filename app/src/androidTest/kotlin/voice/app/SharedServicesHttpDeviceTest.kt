package voice.app

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.common.AppInfoProvider
import voice.core.common.DispatcherProvider
import voice.core.common.comparator.NaturalOrderComparator
import voice.core.update.AnnouncementChecker
import voice.core.update.UpdateAvailable
import voice.core.update.UpdateChecker
import voice.core.update.UpdateNotifier
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

@RunWith(AndroidJUnit4::class)
class SharedServicesHttpDeviceTest {
  private val context: Context get() = ApplicationProvider.getApplicationContext()

  @Before
  fun requireIsolatedPackage() {
    assertEquals("app.timbre.audiobook.validation", context.packageName)
  }

  @Test
  fun SHUI04_unparseableCounterRunPreservesFollowingTitleCharacters() {
    val type = Class.forName("voice.core.common.comparator.ChineseNumeralNormalizer")
    val normalizer = type.getDeclaredField("INSTANCE").get(null)
    val normalize = type.getDeclaredMethod("normalize", String::class.java)
    val first = normalize.invoke(normalizer, "第一部万古神帝.mp3") as String
    val second = normalize.invoke(normalizer, "第一部万界神帝.mp3") as String
    record("SHUI-04-normalization", "first=$first; second=$second")
    assertEquals("第1部万古神帝.mp3", first)
    assertEquals("第1部万界神帝.mp3", second)
  }

  @Test
  fun SHUI04_actualPublicComparatorDistinguishesTheTwoTitles() {
    val result = NaturalOrderComparator.stringComparator.compare("第一部万古神帝.mp3", "第一部万界神帝.mp3")
    record("SHUI-04-comparator", "comparison=$result")
    assertTrue("Different title characters must participate in the production comparator", result != 0)
    assertTrue(NaturalOrderComparator.stringComparator.compare("第二章.mp3", "第十章.mp3") < 0)
  }

  @Test
  fun SV03_successfulEmptyPrimaryDoesNotResurrectMirrorAnnouncement(): Unit = runBlocking {
    announcementCase(primaryCode = 200, primaryBody = "\n \r\n", expected = null)
  }

  @Test
  fun controlSV03_failedPrimaryUsesAvailableMirror(): Unit = runBlocking {
    announcementCase(primaryCode = 503, primaryBody = "unavailable", expected = "withdrawn-mirror-announcement")
  }

  @Test
  fun SV04_sameDayReinstantiationRetainsTheAlreadyFoundUpdate(): Unit = runBlocking {
    AuditHttpServer { AuditHttpResponse(200, body = """{"versionName":"9.9.9","releaseNotes":"synthetic release"}""") }.use { server ->
      val directory = File(context.cacheDir, "audit-update-${UUID.randomUUID()}").apply { mkdirs() }
      suspend fun discover(): Pair<String?, String?> {
        val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lastCheck = intStore(File(directory, "last-check"), storeScope)
        val dismissed = stringStore(File(directory, "dismissed"), storeScope)
        try {
          val checker = UpdateChecker()
          replaceEndpoints(checker, listOf(server.url("/update.json")))
          val notifier =
            UpdateNotifier(
              checker,
              appInfo(),
              DispatcherProvider(),
              lastCheck,
              dismissed,
              availableUpdateStore(File(directory, "available-update"), storeScope),
            )
          checkNow(notifier)
          val value = notifier.update.value
          record(
            "SV-04-${if (value == null) "missing" else "found"}",
            "update=$value; prompt=${notifier.prompt.value}; lastCheck=${lastCheck.data.first()}; requests=${server.requests.size}",
          )
          return value?.versionName to value?.releaseNotes
        } finally {
          storeScope.cancel()
          storeScope.coroutineContext[kotlinx.coroutines.Job]?.join()
        }
      }
      val first = discover()
      assertEquals("9.9.9" to "synthetic release", first)
      val second = discover()
      assertEquals("The same persisted daily throttle must not hide the known release after component recreation", first, second)
      assertEquals("A cached release must not need another network request", 1, server.requests.size)
    }
  }

  @Test
  fun controlSV04_dismissedReleaseStillHasASettingsEntry(): Unit = runBlocking {
    AuditHttpServer { AuditHttpResponse(200, body = """{"versionName":"9.9.9","releaseNotes":"synthetic release"}""") }.use { server ->
      val directory = File(context.cacheDir, "audit-update-dismissed-${UUID.randomUUID()}").apply { mkdirs() }
      val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
      try {
        val lastCheck = intStore(File(directory, "last-check"), storeScope)
        val dismissed = stringStore(File(directory, "dismissed"), storeScope)
        dismissed.updateData { "9.9.9" }
        val checker = UpdateChecker()
        replaceEndpoints(checker, listOf(server.url("/update.json")))
        val notifier =
          UpdateNotifier(
            checker,
            appInfo(),
            DispatcherProvider(),
            lastCheck,
            dismissed,
            availableUpdateStore(File(directory, "available-update"), storeScope),
          )
        checkNow(notifier)
        assertNotNull(notifier.update.value)
        assertNull(notifier.prompt.value)
      } finally {
        storeScope.cancel()
        storeScope.coroutineContext[kotlinx.coroutines.Job]?.join()
      }
    }
  }

  private suspend fun announcementCase(
    primaryCode: Int,
    primaryBody: String,
    expected: String?,
  ) {
    val requests = CopyOnWriteArrayList<String>()
    AuditHttpServer { request ->
      val path = request.requestLine.split(' ')[1]
      requests += path
      if (path == "/primary") {
        AuditHttpResponse(primaryCode, body = primaryBody)
      } else {
        AuditHttpResponse(200, body = "withdrawn-mirror-announcement")
      }
    }.use { server ->
      val checker = AnnouncementChecker()
      val endpointsField = AnnouncementChecker::class.java.getDeclaredField("endpoints").apply { isAccessible = true }

      @Suppress("UNCHECKED_CAST")
      val endpoints = endpointsField.get(null) as MutableList<String>
      val original = endpoints.toList()
      try {
        endpoints.indices.forEach { index -> endpoints[index] = server.url(if (index == 0) "/primary" else "/mirror-$index") }
        val actual = checker.current()
        record("SV-03-$primaryCode", "primaryStatus=$primaryCode; result=$actual; requests=$requests")
        assertTrue("The genuine primary HTTP request must have executed", requests.contains("/primary"))
        assertEquals("A successful empty primary is authoritative", expected, actual)
        if (primaryCode == 200) assertEquals(listOf("/primary"), requests.toList())
      } finally {
        original.indices.forEach { endpoints[it] = original[it] }
      }
    }
  }

  private fun replaceEndpoints(
    checker: UpdateChecker,
    values: List<String>,
  ) {
    UpdateChecker::class.java.getDeclaredField("endpoints").apply { isAccessible = true }.set(checker, values)
  }

  private suspend fun checkNow(notifier: UpdateNotifier): Unit = suspendCoroutineUninterceptedOrReturn { continuation ->
    val method = UpdateNotifier::class.java.getDeclaredMethod("checkIfDue", Continuation::class.java).apply { isAccessible = true }
    try {
      method.invoke(notifier, continuation)
    } catch (failure: InvocationTargetException) {
      throw requireNotNull(failure.cause)
    }
  }

  private fun appInfo(): AppInfoProvider = object : AppInfoProvider {
    override val versionName = "1.0.0"
    override val installStamp = 0L
    override val analyticsIncluded = false
    override val supportDevelopmentIncluded = false
  }

  private fun availableUpdateStore(
    file: File,
    scope: CoroutineScope,
  ): DataStore<UpdateAvailable?> {
    val type = Class.forName("voice.core.update.AvailableUpdateSerializer")
    val field = type.getDeclaredField("INSTANCE").apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    val serializer = field.get(null) as Serializer<UpdateAvailable?>
    return DataStoreFactory.create(serializer = serializer, scope = scope, produceFile = { file })
  }

  private fun intStore(
    file: File,
    scope: CoroutineScope,
  ): DataStore<Int> = DataStoreFactory.create(
    serializer = object : Serializer<Int> {
      override val defaultValue = 0
      override suspend fun readFrom(input: InputStream): Int = input.readBytes().decodeToString().toInt()
      override suspend fun writeTo(
        t: Int,
        output: OutputStream,
      ) {
        output.write(t.toString().encodeToByteArray())
      }
    },
    scope = scope,
    produceFile = { file },
  )

  private fun stringStore(
    file: File,
    scope: CoroutineScope,
  ): DataStore<String> = DataStoreFactory.create(
    serializer = object : Serializer<String> {
      override val defaultValue = ""
      override suspend fun readFrom(input: InputStream): String = input.readBytes().decodeToString()
      override suspend fun writeTo(
        t: String,
        output: OutputStream,
      ) {
        output.write(t.encodeToByteArray())
      }
    },
    scope = scope,
    produceFile = { file },
  )

  private fun record(
    name: String,
    message: String,
  ) {
    Log.i("AuditSharedServices", "$name: $message")
    File(context.filesDir, "audit-evidence/services").apply { mkdirs() }.resolve("$name.txt").writeText(message)
  }
}
