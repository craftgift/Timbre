package voice.features.cloudDrive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import voice.core.cloudDrive.CloudDriveAuthenticationException
import voice.core.cloudDrive.CloudDriveEntry
import voice.core.cloudDrive.CloudDriveLibrary
import voice.core.cloudDrive.CloudDrivePlayback
import voice.core.cloudDrive.CloudDriveProvider
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.common.comparator.NaturalOrderComparator
import voice.core.data.isAudioFileName
import voice.core.playback.PlayerController
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

data class CloudDriveBrowseState(
  val path: List<CloudDriveEntry> = emptyList(),
  val entries: List<CloudDriveEntry> = emptyList(),
  val loading: Boolean = true,
  val busy: Boolean = false,
  val error: CloudDriveError? = null,
  /** The folder is already on the shelf, so there is nothing left to add. */
  val alreadyMapped: Boolean = false,
)

@AssistedInject
class CloudDriveBrowseViewModel(
  private val library: CloudDriveLibrary,
  private val playback: CloudDrivePlayback,
  private val player: PlayerController,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
  @Assisted private val accountId: String,
  @Assisted private val origin: Origin,
) {
  private val scope = MainScope(dispatcherProvider)
  private val state = MutableStateFlow(CloudDriveBrowseState())
  private var work: Job? = null
  private var generation = 0L

  val provider: CloudDriveProvider? get() = library.providers.firstOrNull { it.id == accountId.substringBefore(':') }

  @Composable
  fun viewState(): CloudDriveBrowseState = state.collectAsState().value

  fun start(
    rootName: String,
    folderId: String? = null,
  ) {
    val targetId = folderId ?: provider?.rootFolderId ?: "0"
    load(state.value.path.ifEmpty { listOf(CloudDriveEntry(targetId, rootName, true)) })
  }

  fun open(entry: CloudDriveEntry) {
    val snapshot = state.value
    if (snapshot.loading || snapshot.busy || entry !in snapshot.entries) return
    if (entry.isDirectory) {
      load(snapshot.path + entry)
    } else if (entry.name.isAudioFileName()) {
      val folder = snapshot.path.lastOrNull() ?: return
      val current = ++generation
      state.update { it.copy(busy = true, error = null) }
      work = scope.launch {
        try {
          // Leaving this screen cancels work, so finish the player handoff here.
          val book = playback.prepare(accountId, folder, snapshot.entries, entry)
          ensureCurrent(current)
          player.playBook(book, autoPlay = false)
          ensureCurrent(current)
          navigator.goTo(Destination.Playback(book.id))
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          if (current == generation) {
            state.update { it.copy(error = error.toViewError()) }
          }
        } finally {
          if (current == generation) state.update { it.copy(busy = false) }
        }
      }
    }
  }

  fun up() {
    if (state.value.busy || state.value.loading || state.value.path.size <= 1) return
    load(state.value.path.dropLast(1))
  }

  fun retry() {
    if (!state.value.busy && state.value.path.isNotEmpty()) load(state.value.path, refresh = true)
  }

  private fun load(
    path: List<CloudDriveEntry>,
    refresh: Boolean = false,
  ) {
    if (state.value.busy) return
    work?.cancel()
    val current = ++generation
    state.update { it.copy(path = path, loading = true, entries = emptyList(), error = null) }
    work = scope.launch {
      try {
        val entries = library.browse(accountId, path.last().id, refresh = refresh)
          .sortedWith(
            compareByDescending<CloudDriveEntry> { it.isDirectory }.thenComparator { left, right ->
              NaturalOrderComparator.stringComparator.compare(left.name, right.name)
            },
          )
        ensureCurrent(current)
        // Whether the folder is already mapped is a hint for the add button, so
        // a store read that fails must not take the listing down with it.
        val folder = path.lastOrNull()
        val mapped = folder != null && runCatching {
          library.mappings().first().any { it.accountId == accountId && it.entry.id == folder.id }
        }.getOrDefault(false)
        ensureCurrent(current)
        state.update { it.copy(entries = entries, alreadyMapped = mapped) }
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        if (current == generation) state.update { it.copy(error = error.toViewError()) }
      } finally {
        if (current == generation) state.update { it.copy(loading = false) }
      }
    }
  }

  fun mapFolder() {
    val snapshot = state.value
    val folder = snapshot.path.lastOrNull() ?: return
    if (snapshot.loading || snapshot.busy || snapshot.error != null) return
    val current = ++generation
    state.update { it.copy(busy = true, error = null) }
    work = scope.launch {
      try {
        library.mapFolder(accountId, folder)
        ensureCurrent(current)
        navigator.setRoot(if (origin == Origin.Onboarding) Destination.OnboardingCompletion else Destination.BookOverview)
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        if (current == generation) state.update { it.copy(error = error.toViewError()) }
      } finally {
        if (current == generation) state.update { it.copy(busy = false) }
      }
    }
  }

  fun login() {
    stop()
    val current = generation
    work = scope.launch {
      try {
        val account = library.accounts().first().firstOrNull { it.id == accountId }
        ensureCurrent(current)
        val providerId = account?.providerId ?: accountId.substringBefore(':')
        if (library.providers.any { it.id == providerId }) {
          navigator.goTo(Destination.CloudDriveLogin(providerId, origin))
        } else {
          navigator.goBack()
        }
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        if (current == generation) state.update { it.copy(error = CloudDriveError.Network) }
      }
    }
  }

  private suspend fun ensureCurrent(current: Long) {
    currentCoroutineContext().ensureActive()
    if (current != generation) throw CancellationException("Cloud drive page is no longer active")
  }

  fun stop() {
    generation++
    work?.cancel()
    state.update { it.copy(loading = false, busy = false) }
  }

  fun back() {
    val parent = state.value.path.dropLast(1)
    stop()
    if (parent.isNotEmpty()) {
      load(parent)
    } else {
      navigator.goBack()
    }
  }

  @AssistedFactory
  interface Factory {
    fun create(
      accountId: String,
      origin: Origin,
    ): CloudDriveBrowseViewModel
  }
}

private fun Exception.toViewError(): CloudDriveError =
  if (this is CloudDriveAuthenticationException) CloudDriveError.Authentication else CloudDriveError.Network
