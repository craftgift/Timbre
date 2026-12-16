package voice.features.webdav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.webdav.WebDavBackupService
import voice.core.webdav.WebDavException
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavResource
import voice.core.webdav.WebDavServer
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin

data class WebDavBackupFolderViewState(
  /** Shown while no server has been picked yet. */
  val servers: List<ServerOption> = emptyList(),
  /** Null while the server list is on screen. */
  val serverId: String? = null,
  val serverName: String? = null,
  /** Server base directory of the picked server. */
  val rootUrl: String = "",
  /** Directory currently open, or the picked folder once browsing started. */
  val path: String = "",
  val entries: List<Entry> = emptyList(),
  val loading: Boolean = true,
  val error: WebDavBrowseError? = null,
  val saving: Boolean = false,
) {
  val browsing: Boolean get() = serverId != null
  val canUseCurrentFolder: Boolean get() = browsing && path.isNotBlank() && !loading && error == null && !saving

  /** Path below the server base directory, "/" for the base itself. */
  val relativePath: String
    get() {
      if (!browsing) return ""
      val rest = path.removePrefix(rootUrl).ifEmpty { "" }
      return rest.ifEmpty { "/" }
    }

  data class ServerOption(
    val id: String,
    val name: String,
  )

  data class Entry(
    val url: String,
    val name: String,
  )
}

/**
 * Picks the folder the shelf backup is written to and read from. The shelf
 * backup and the restore both use whatever is picked here.
 */
@AssistedInject
class WebDavBackupFolderViewModel(
  private val webDavLibrary: WebDavLibrary,
  private val backupService: WebDavBackupService,
  dispatcherProvider: DispatcherProvider,
  private val navigator: Navigator,
  @Assisted
  private val origin: Origin,
) {

  private val scope = MainScope(dispatcherProvider)
  private var requestGeneration = 0L
  private var loadJob: Job? = null

  private val state = MutableStateFlow(WebDavBackupFolderViewState())

  @Composable
  fun viewState(): WebDavBackupFolderViewState {
    val value by state.collectAsState()
    return value
  }

  init {
    val generation = requestGeneration
    scope.launch {
      try {
        val servers = webDavLibrary.servers().first()
        if (generation != requestGeneration) return@launch
        if (servers.isEmpty()) {
          state.update { it.copy(servers = emptyList(), loading = false) }
          return@launch
        }
        // a single server has nothing to choose, go straight to its folders
        if (servers.size == 1) {
          openServer(servers.first(), generation)
        } else {
          state.update {
            it.copy(
              servers = servers.map { server -> WebDavBackupFolderViewState.ServerOption(server.id, server.name) },
              loading = false,
            )
          }
        }
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        if (generation == requestGeneration) {
          state.update { it.copy(loading = false, error = WebDavBrowseError.Generic) }
        }
      }
    }
  }

  fun chooseServer(serverId: String) {
    if (state.value.saving) return
    val generation = ++requestGeneration
    loadJob?.cancel()
    state.update { it.copy(loading = true, error = null) }
    scope.launch {
      try {
        val server = webDavLibrary.server(serverId)
        if (generation != requestGeneration) return@launch
        if (server == null) {
          state.update { it.copy(loading = false, error = WebDavBrowseError.Generic) }
          return@launch
        }
        openServer(server, generation)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        if (generation == requestGeneration) {
          state.update { it.copy(loading = false, error = WebDavBrowseError.Generic) }
        }
      }
    }
  }

  private suspend fun openServer(
    server: WebDavServer,
    generation: Long,
  ) {
    val current = try {
      backupService.currentLocation()
    } catch (e: CancellationException) {
      throw e
    } catch (_: Exception) {
      if (generation == requestGeneration) {
        state.update { it.copy(loading = false, error = WebDavBrowseError.Generic) }
      }
      return
    }
    if (generation != requestGeneration) return
    val start = if (current?.serverId == server.id) current.folderUrl else server.baseUrl
    state.update {
      it.copy(
        serverId = server.id,
        serverName = server.name,
        rootUrl = server.baseUrl.trimEnd('/'),
        path = start,
        entries = emptyList(),
        loading = true,
        error = null,
      )
    }
    load(start)
  }

  fun load(url: String) {
    val current = state.value
    val serverId = current.serverId ?: return
    if (current.saving) return
    val generation = ++requestGeneration
    loadJob?.cancel()
    state.update { it.copy(loading = true, error = null) }
    loadJob = scope.launch {
      try {
        val entries = webDavLibrary.list(serverId, url)
          .filter { it.isDirectory }
          .sortedBy { it.name.lowercase() }
          .map { resource: WebDavResource -> WebDavBackupFolderViewState.Entry(resource.url, resource.name) }
        currentCoroutineContext().ensureActive()
        if (generation != requestGeneration) return@launch
        state.update { it.copy(path = url.trimEnd('/'), entries = entries, loading = false) }
      } catch (e: CancellationException) {
        throw e
      } catch (_: WebDavException.Auth) {
        if (generation == requestGeneration) state.update { it.copy(loading = false, error = WebDavBrowseError.Auth) }
      } catch (_: WebDavException.Forbidden) {
        if (generation == requestGeneration) state.update { it.copy(loading = false, error = WebDavBrowseError.Forbidden) }
      } catch (_: Exception) {
        if (generation == requestGeneration) state.update { it.copy(loading = false, error = WebDavBrowseError.Generic) }
      }
    }
  }

  fun open(entry: WebDavBackupFolderViewState.Entry) {
    load(entry.url)
  }

  fun up() {
    val current = state.value
    if (current.saving || !current.browsing || current.path.trimEnd('/') == current.rootUrl) return
    val parent = current.path.trimEnd('/').substringBeforeLast('/', missingDelimiterValue = "")
    if (parent.length < current.rootUrl.length) {
      load(current.rootUrl)
    } else {
      load(parent)
    }
  }

  /** Writes the open directory as the backup location and returns to the hub. */
  fun useCurrentFolder() {
    val current = state.value
    val serverId = current.serverId ?: return
    if (!current.canUseCurrentFolder) return
    val generation = requestGeneration
    state.update { it.copy(saving = true) }
    scope.launch {
      try {
        backupService.setLocation(serverId = serverId, folderUrl = current.path)
        if (generation == requestGeneration) navigator.goBack()
      } catch (e: CancellationException) {
        if (generation == requestGeneration) state.update { it.copy(saving = false) }
        throw e
      } catch (_: WebDavException.Auth) {
        if (generation == requestGeneration) state.update { it.copy(saving = false, error = WebDavBrowseError.Auth) }
      } catch (_: WebDavException.Forbidden) {
        if (generation == requestGeneration) state.update { it.copy(saving = false, error = WebDavBrowseError.Forbidden) }
      } catch (_: Exception) {
        if (generation == requestGeneration) state.update { it.copy(saving = false, error = WebDavBrowseError.Generic) }
      }
    }
  }

  fun back() {
    if (state.value.saving) return
    requestGeneration++
    loadJob?.cancel()
    navigator.goBack()
  }

  /** Opens the server list so a missing server can be added without leaving the flow. */
  fun openServers() {
    if (state.value.saving) return
    requestGeneration++
    loadJob?.cancel()
    navigator.goTo(Destination.WebDavServers(origin))
  }

  @AssistedFactory
  interface Factory {
    fun create(origin: Origin): WebDavBackupFolderViewModel
  }
}
