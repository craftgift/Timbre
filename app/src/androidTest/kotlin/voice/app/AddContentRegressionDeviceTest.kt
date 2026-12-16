package voice.app

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import okio.Buffer
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.common.DispatcherProvider
import voice.navigation.Destination
import voice.navigation.NavigationCommand
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AddContentRegressionDeviceTest {
  @Before
  fun assertIsolatedPackage() {
    assertEquals(ExtensionDeviceFixtures.VALIDATION_APP_ID, context().packageName)
  }

  @Test
  fun SET02_backSuppressesLateDefaultImportRootReplacement() = runBlocking {
    scenario(Origin.Default, leaveBeforeCompletion = false)
    scenario(Origin.Default, leaveBeforeCompletion = true)
  }

  @Test
  fun SET02_backSuppressesLateOnboardingImportRootReplacement() = runBlocking {
    scenario(Origin.Onboarding, leaveBeforeCompletion = false)
    scenario(Origin.Onboarding, leaveBeforeCompletion = true)
  }

  private suspend fun scenario(
    origin: Origin,
    leaveBeforeCompletion: Boolean,
  ): Unit = coroutineScope {
    val case = "SET02-${origin.name}-${if (leaveBeforeCompletion) "back" else "control"}"
    ExtensionDeviceFixtures(case).use { fixture ->
      val bytes = fixture.archive("source", "validation.set02", "set02_source", "registerSource({id:'set02_source'});")
      val entered = CompletableDeferred<Unit>()
      val release = CountDownLatch(1)
      val expired = AtomicBoolean()
      val server = fixture.server { request ->
        check(request.url.encodedPath == "/source.jdr")
        val _ = entered.complete(Unit)
        if (!release.await(10, TimeUnit.SECONDS)) expired.set(true)
        MockResponse.Builder().body(Buffer().write(bytes)).build()
      }
      val navigator = Navigator()
      val commands = CopyOnWriteArrayList<NavigationCommand>()
      val wentBack = CompletableDeferred<Unit>()
      val observer = launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
        navigator.navigationCommands.collect { command ->
          val _ = commands.add(command)
          if (command == NavigationCommand.GoBack) {
            val _ = wentBack.complete(Unit)
          }
        }
      }
      val modelClass = Class.forName("voice.features.folderPicker.addcontent.AddContentViewModel")
      val model = modelClass.declaredConstructors.single { !it.isSynthetic && it.parameterCount == 4 }.run {
        isAccessible = true
        newInstance(fixture.manager, DispatcherProvider(), navigator, origin)
      }
      val modelScope = modelClass.getDeclaredField("scope").run {
        isAccessible = true
        get(model) as CoroutineScope
      }
      var importing: Job? = null
      try {
        val sourceClass = Class.forName("voice.features.folderPicker.addcontent.SourceImport" + '$' + "Url")
        val source = sourceClass.getDeclaredConstructor(String::class.java).newInstance(server.url("/source.jdr").toString())
        withContext(Dispatchers.Main.immediate) {
          invoke(model, "importSource", source)
          importing = checkNotNull(modelScope.coroutineContext[Job]).children.single()
        }
        withTimeout(5_000) { entered.await() }
        fixture.record("gate-entered", "origin=$origin; leave=$leaveBeforeCompletion; kind=actual-HTTP-download")
        if (leaveBeforeCompletion) {
          withContext(Dispatchers.Main.immediate) { invoke(model, "back") }
          withTimeout(5_000) { wentBack.await() }
        }
        release.countDown()
        withTimeout(10_000) { checkNotNull(importing).join() }
        withContext(Dispatchers.Main.immediate) {
          yield()
          yield()
        }
        val installed = fixture.manager.installed().map { it.manifest.id }
        val expected = NavigationCommand.SetRoot(Destination.BookOverview)
        val outcome = commands.toList()
        record(case, origin, leaveBeforeCompletion, installed, outcome, expired.get())
        fixture.record("before-assert", "installed=$installed; commands=$outcome; gateExpired=${expired.get()}")
        assertFalse(expired.get(), "Fixture gate expired before the driver released it")
        if (leaveBeforeCompletion) {
          assertEquals(listOf(NavigationCommand.GoBack), outcome, "SET-02: a completed import must not navigate after its page went back")
        } else {
          assertEquals(listOf("validation.set02"), installed, "Healthy prerequisite must install the actual JDR package")
          assertEquals(listOf(expected), outcome, "Healthy prerequisite must navigate once after installation")
          assertTrue(File(fixture.manager.packageDir("validation.set02"), "source.js").isFile)
        }
      } finally {
        release.countDown()
        withContext(NonCancellable) {
          withTimeout(10_000) { importing?.cancelAndJoin() }
          observer.cancelAndJoin()
          modelScope.cancel()
          (Navigator::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(navigator) as CoroutineScope).cancel()
        }
      }
    }
  }

  private fun invoke(
    model: Any,
    name: String,
    vararg arguments: Any,
  ) {
    val method = model.javaClass.declaredMethods.single {
      it.name.substringBefore('$') == name && it.parameterCount == arguments.size
    }
    method.isAccessible = true
    val _ = method.invoke(model, *arguments)
  }

  private fun record(
    case: String,
    origin: Origin,
    left: Boolean,
    installed: List<String>,
    commands: List<NavigationCommand>,
    gateExpired: Boolean,
  ) {
    val target = context()
    assertEquals(ExtensionDeviceFixtures.VALIDATION_APP_ID, target.packageName)
    val label = InstrumentationRegistry.getArguments().getString("setRunLabel").orEmpty()
      .replace(Regex("[^A-Za-z0-9_-]"), "_").take(60).ifEmpty { "unspecified" }
    val json = buildJsonObject {
      put("id", "SET-02")
      put("scenario", case)
      put("packageName", target.packageName)
      put("origin", origin.name)
      put("leftBeforeDownloadCompleted", left)
      put("installed", installed.joinToString())
      put("commands", commands.joinToString())
      put("gateExpired", gateExpired)
      put("layer", "real-VM-Navigator-ExtensionManager-JDR-diskStore-loopback-HTTP")
    }.toString()
    val directory = File(target.filesDir, "audit-evidence").apply { check(isDirectory || mkdirs()) }
    File(directory, "$case-$label.json").writeText(json)
    Log.i("SettingsValidation", json)
  }

  private fun context(): Context = ApplicationProvider.getApplicationContext()
}
