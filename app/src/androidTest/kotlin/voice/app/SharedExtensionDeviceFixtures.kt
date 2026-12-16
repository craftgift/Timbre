package voice.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.currentComposer
import androidx.compose.runtime.remember
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import voice.core.common.DispatcherProvider
import voice.core.extension.ExtensionAuthService
import voice.core.extension.ExtensionEngineProvider
import voice.core.extension.ExtensionSessionStore
import voice.core.extension.ExtensionSourceBackend
import voice.core.extension.engine.JsSourceEngine
import voice.core.online.ExtensionOnlineSource
import voice.core.online.OnlineBook
import voice.core.online.OnlineChapterStore
import voice.core.online.OnlineCoverStore
import voice.core.online.OnlineSourceClient
import voice.core.online.OnlineSourceService
import voice.features.extensions.ExtensionsViewModel
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class SharedExtensionDeviceFixtures(language: String) : Closeable {
  val extension = ExtensionDeviceFixtures("SHUI02-$language")
  val manager = extension.manager
  val target: Context = ApplicationProvider.getApplicationContext()
  val localeContext: Context
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val json = Json { ignoreUnknownKeys = true }
  private val http = OkHttpClient()
  private val services = mutableListOf<OnlineSourceService>()
  val booksFile = File(extension.caseDirectory, "shared-stores/books.json")
  private val books = store("books", emptyList<OnlineBook>(), ListSerializer(OnlineBook.serializer()))
  private val enabled = store("enabled", false, Boolean.serializer())
  private val base = store("base", "", String.serializer())
  private val credential = store("credential", "", String.serializer())
  private val token = store("token", "", String.serializer())
  private val chaptersDirectory = File(extension.caseDirectory, "shared-chapters")
  val chapters = OnlineChapterStore(chaptersDirectory)
  private val covers = OnlineCoverStore(File(extension.caseDirectory, "shared-covers"))
  val provider = ExtensionEngineProvider(manager, extension.session)
  private var preparedEngine: JsSourceEngine? = null
  val service = service(ExtensionSourceBackend(provider, manager))
  private val navigator = Navigator()
  private val auth = ExtensionAuthService::class.java
    .getDeclaredConstructor(ExtensionEngineProvider::class.java, ExtensionSessionStore::class.java)
    .apply { isAccessible = true }.newInstance(provider, extension.session)
  val listener = ExtensionsViewModel(
    application = ApplicationProvider.getApplicationContext(),
    extensionManager = manager,
    authService = auth,
    dispatcherProvider = DispatcherProvider(),
    navigator = navigator,
    origin = Origin.Default,
  )
  private val evidence = File(target.filesDir, "audit-evidence/shared-extension/${extension.caseDirectory.name}")

  init {
    assertEquals(ExtensionDeviceFixtures.VALIDATION_APP_ID, target.packageName)
    val configuration = Configuration(target.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
    localeContext = target.createConfigurationContext(configuration)
    assertTrue(evidence.mkdirs())
    assertTrue(evidence.canonicalFile.toPath().startsWith(target.filesDir.canonicalFile.toPath()))
    note(
      "setup",
      "Android component+production dialog rendering; language=$language; evidence=$evidence; not navigation UI E2E or audio decoding",
    )
  }

  suspend fun installAndAddShelf(): OnlineBook {
    val script = """
      registerSource({
        id:'$SOURCE_ID',
        async search(){return [{id:'$BOOK_ID',bookTitle:'SHUI02 synthetic book'}]},
        async chapters(){return [
          {chapter_id:'c1',title:'Control chapter',order:1,duration:60},
          {chapter_id:'c2',title:'Unresolved chapter',order:2,duration:60}
        ]},
        async audio(params){return 'https://audio.fixture.invalid/' + params.chapterId + '.mp3'}
      });
    """.trimIndent()
    extension.install(extension.archive("shui02-source", PACKAGE_ID, SOURCE_ID, script))
    provider.useEngine(SOURCE_ID) { preparedEngine = it }
    val result = service.search(SOURCE, "synthetic").single()
    val chapterList = service.chapters(SOURCE, result.bookId)
    assertEquals(listOf("c1", "c2"), chapterList.map { it.id })
    val book = OnlineBook(
      SOURCE,
      result.bookId,
      result.title,
      chapters = chapterList,
      currentChapterId = "c1",
      positionMs = 12_000,
    )
    service.addToShelf(book)
    note("shelf-added", "record=$book; persistedFile=$booksFile; bytes=${booksFile.length()}")
    return book
  }

  fun freshService(): OnlineSourceService = service(ExtensionSourceBackend(ExtensionEngineProvider(manager, extension.session), manager))

  fun shelfOnDisk(): List<OnlineBook> = json.decodeFromString(ListSerializer(OnlineBook.serializer()), booksFile.readText())

  suspend fun chaptersOnDisk(key: String) = OnlineChapterStore(chaptersDirectory).chapters(key)

  @OptIn(InternalComposeApi::class)
  @Composable
  fun UninstallDialog() {
    val state = listener.viewState()
    if (state.uninstallManifestId != null) {
      val entry = remember {
        Class.forName("voice.features.extensions.ExtensionsScreenKt")
          .declaredMethods.single { it.name == "ExtensionsUninstallConfirmView" && it.parameterCount == 3 }
          .apply { isAccessible = true }
      }
      val composer = currentComposer
      try {
        val _ = entry.invoke(null, listener, composer, 0)
      } catch (error: java.lang.reflect.InvocationTargetException) {
        throw error.targetException
      }
    }
  }

  private fun service(backend: ExtensionOnlineSource): OnlineSourceService {
    val constructor = OnlineSourceService::class.java.declaredConstructors.single { it.parameterCount == 11 }
    constructor.isAccessible = true
    return (
      constructor.newInstance(
        enabled, base, credential, token, books, chapters, covers, http,
        OnlineSourceClient.create(http), DispatcherProvider(), setOf(backend),
      ) as OnlineSourceService
      ).also { services += it }
  }

  private fun <T> store(
    name: String,
    initial: T,
    serializer: KSerializer<T>,
  ): DataStore<T> = DataStoreFactory.create(
    serializer = object : Serializer<T> {
      override val defaultValue = initial
      override suspend fun readFrom(input: InputStream): T = json.decodeFromString(serializer, input.readBytes().toString(Charsets.UTF_8))
      override suspend fun writeTo(
        t: T,
        output: OutputStream,
      ) {
        output.write(json.encodeToString(serializer, t).toByteArray(Charsets.UTF_8))
      }
    },
    scope = scope,
    produceFile = { File(extension.caseDirectory, "shared-stores/$name.json") },
  )

  fun note(
    event: String,
    detail: String,
  ) {
    extension.record("SHUI02-$event", detail)
    File(evidence, "events.txt").appendText("$event\n$detail\n")
  }

  fun captureDialog() {
    val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
    try {
      File(evidence, "production-uninstall-dialog.png").outputStream().use { output ->
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
      }
    } finally {
      bitmap.recycle()
    }
  }

  override fun close() {
    preparedEngine?.close()
    listOf(listener, navigator).forEach { component ->
      val componentScope = component.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(component) as CoroutineScope
      componentScope.cancel()
    }
    services.forEach { service ->
      val coverScope = service.javaClass.getDeclaredField("coverScope").apply { isAccessible = true }.get(service) as CoroutineScope
      coverScope.cancel()
    }
    scope.cancel()
    http.dispatcher.cancelAll()
    http.dispatcher.executorService.shutdown()
    http.connectionPool.evictAll()
    extension.close()
  }

  companion object {
    const val PACKAGE_ID = "validation.shui02"
    const val SOURCE_ID = "shared_uninstall"
    const val SOURCE = "jdr:$SOURCE_ID"
    const val BOOK_ID = "synthetic-book"
  }
}
