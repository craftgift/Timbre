@file:Suppress("ktlint:standard:max-line-length")

package voice.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.State
import androidx.datastore.core.DataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import voice.core.common.DispatcherProvider
import voice.core.common.PlaybackIoGate
import voice.core.common.rootGraphAs
import voice.core.data.BookId
import voice.core.data.folders.AudiobookFolderSnapshot
import voice.core.data.folders.AudiobookFolders
import voice.core.data.folders.DocumentFileWithUri
import voice.core.data.folders.FolderType
import voice.core.data.folders.RemoteBookSources
import voice.core.playback.PlayerController
import voice.core.playback.session.ImageFileProvider
import voice.core.playback.session.MediaItemProvider
import voice.core.scanner.MediaScanTrigger
import voice.core.scanner.ScanProgressReporter
import voice.features.bookOverview.bottomSheet.BottomSheetItem
import voice.features.bookOverview.collections.model.ShelfCollectionsStore
import voice.features.bookOverview.deleteBook.DeleteBookViewModel
import voice.features.bookOverview.deleteBook.DeleteBookViewState
import voice.features.bookOverview.di.BookOverviewGraph
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal class BookshelfDeletionDeviceComponents(
  private val documents: BookshelfDocumentsDeviceFixture,
  data: DataRepositoryDeviceFixtures,
  online: OnlineDeviceFixture,
  shelf: ShelfCollectionsStore,
  private val lifecycle: BookshelfDeletionDeviceLifecycle,
) {
  val removedRegistrations: MutableSet<BookId> = ConcurrentHashMap.newKeySet()
  private val application = documents.context.applicationContext as Application
  private val folders = object : AudiobookFolders {
    override fun all(): Flow<Map<FolderType, List<DocumentFileWithUri>>> = flowOf(emptyMap())
    override fun snapshot(): Flow<AudiobookFolderSnapshot> = flowOf(AudiobookFolderSnapshot(emptyMap(), emptyMap(), emptySet()))
    override suspend fun add(
      uri: Uri,
      type: FolderType,
    ): Unit = error("This deletion fixture does not register real folders")
    override suspend fun remove(
      uri: Uri,
      folderType: FolderType,
    ): Unit = error("Unexpected folder removal API")
    override suspend fun hasAnyFolders(): Boolean = true
    override suspend fun removeBookRegistration(bookId: BookId) {
      val _ = removedRegistrations.add(bookId)
    }
    override suspend fun migrateLegacyFolders(): Unit = Unit
  }
  private val remote = object : RemoteBookSources {
    override fun books(): Flow<List<DocumentFileWithUri>> = flowOf(emptyList())
    override suspend fun removeBookRegistration(bookId: BookId): Boolean = false
    override suspend fun hasAnyBooks(): Boolean = false
  }
  private val remoteComponents = lifecycle.construct("remote-components") {
    BookshelfDeletionRemoteComponents(application, data, shelf, lifecycle)
  }
  private val template = rootGraphAs<BookOverviewGraph.Factory.Provider>().bookOverviewGraphProviderFactory.create().deleteBookViewModel.also {
    lifecycle.ownScope("template-model", it).cancel()
  }
  private val templateTrigger = field(template, "mediaScanTrigger")
  private val templateScanner = field(templateTrigger, "scanner")
  private val reporter = ScanProgressReporter()

  // The clone owns this case's content repo. Its inputs stay empty, so neither
  // media analysis nor cover lookup can reach any shared book or source.
  private val scanner = construct(
    templateScanner.javaClass,
    data.contents,
    field(templateScanner, "chapterParser"),
    field(templateScanner, "bookParser"),
    field(templateScanner, "deviceHasPermissionBug"),
    reporter,
    PlaybackIoGate(),
  )
  private val trigger = construct(
    MediaScanTrigger::class.java,
    folders,
    remote,
    scanner,
    field(templateTrigger, "coverScanner"),
    remoteComponents.emptyScanBooks,
    reporter,
    BookshelfDeletionStore(1),
    Semaphore(1),
    remoteComponents.library,
  ).also { val _ = lifecycle.ownScope("clone-trigger", it) }
  private val current = BookshelfDeletionStore<BookId?>(null)
  private val items = MediaItemProvider(data.books, application, data.chapters, data.contents, ImageFileProvider(application), current)
  private val model = DeleteBookViewModel(
    application, folders, shelf, trigger, data.books, remoteComponents.coordinator, online.service,
    PlayerController(application, current, data.contents, items, online.catalog), online.cache, DispatcherProvider(),
  ).also { val _ = lifecycle.ownScope("deletion-model", it) }
  private val modelScope = field(model, "scope") as CoroutineScope

  init {
    assertSame(remoteComponents.library, field(trigger, "webDavLibrary"))
    assertSame(remoteComponents.coordinator, field(model, "remoteLibraryMutationCoordinator"))
    assertSame(remoteComponents.emptyScanBooks, field(trigger, "bookRepo"))
  }

  suspend fun selectBook(id: BookId) {
    lifecycle.requireOpen()
    withContext(Dispatchers.Main.immediate) {
      model.onItemClick(id, BottomSheetItem.DeleteBook)
      val state = (field(model, "_state") as State<*>).value as DeleteBookViewState
      assertTrue(state.canDeleteFiles)
      invoke("onDeleteCheckBoxCheck", true)
    }
  }

  suspend fun confirmDeletion() {
    lifecycle.requireOpen()
    withContext(Dispatchers.Main.immediate) { invoke("onConfirmDeletion") }
  }

  suspend fun awaitDeletion() {
    lifecycle.requireOpen()
    withTimeout(10_000) {
      checkNotNull(modelScope.coroutineContext[Job]).children.toList().forEach { it.join() }
    }
  }

  private fun invoke(
    name: String,
    vararg arguments: Any,
  ) {
    val method = model.javaClass.declaredMethods.single {
      it.name.substringBefore('$') == name && it.parameterCount == arguments.size
    }
    method.isAccessible = true
    val _ = method.invoke(model, *arguments)
  }

  private fun field(
    instance: Any,
    name: String,
  ): Any = instance.javaClass.getDeclaredField(name).run {
    isAccessible = true
    requireNotNull(get(instance))
  }

  private fun <T : Any> construct(
    type: Class<T>,
    vararg arguments: Any,
  ): T {
    val constructor = type.declaredConstructors.single { !it.isSynthetic && it.parameterCount == arguments.size }
    constructor.isAccessible = true
    return requireNotNull(type.cast(constructor.newInstance(*arguments)))
  }
}

private class BookshelfDeletionStore<T>(initial: T) : DataStore<T> {
  private val state = MutableStateFlow(initial)
  override val data: Flow<T> get() = state
  override suspend fun updateData(transform: suspend (T) -> T): T = transform(state.value).also { state.value = it }
}
