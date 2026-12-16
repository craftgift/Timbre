package voice.features.webdav

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.webdav.WebDavLibrary
import voice.core.webdav.WebDavProbeResult
import voice.core.webdav.WebDavServer
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.IOException

enum class WebDavTestOutcome {
  Success,
  RangeMissing,
  AuthError,
  Forbidden,
  CertificateError,
  NetworkError,
  InvalidAddress,
  SaveError,
  MissingPassword,
}

data class WebDavServerDialog(
  val existingId: String?,
  val name: String,
  val url: String,
  val username: String,
  val password: String,
  val trustAllCertificates: Boolean,
  val testing: Boolean = false,
  val testOutcome: WebDavTestOutcome? = null,
  val saving: Boolean = false,
)

data class WebDavServersViewState(
  val servers: List<WebDavServer>,
  val needsPasswordReEntry: Set<String> = emptySet(),
  val dialog: WebDavServerDialog?,
  val deleteCandidate: WebDavServer?,
  val deleting: Boolean = false,
  val deleteFailed: Boolean = false,
  val loadFailed: Boolean = false,
)

@AssistedInject
class WebDavServersViewModel(
  private val webDavLibrary: WebDavLibrary,
  dispatcherProvider: DispatcherProvider,
  private val navigator: Navigator,
  @Assisted
  private val origin: Origin,
) {

  private val scope = MainScope(dispatcherProvider)

  private val dialog = MutableStateFlow<WebDavServerDialog?>(null)
  private var dialogSession = 0L
  private var connectionGeneration = 0L

  private data class DeleteState(
    val server: WebDavServer,
    val deleting: Boolean = false,
    val failed: Boolean = false,
  )

  private val deletion = MutableStateFlow<DeleteState?>(null)
  private val reload = MutableStateFlow(0L)

  @Composable
  fun viewState(): WebDavServersViewState {
    val attempt by reload.collectAsState()
    val servers by produceState<List<WebDavServer>?>(initialValue = emptyList(), key1 = attempt) {
      try {
        webDavLibrary.servers().collect { value = it }
      } catch (_: IOException) {
        value = null
      }
    }
    val dialogState by dialog.collectAsState()
    val deleteState by deletion.collectAsState()
    // Keystore decrypt runs off the composition thread and only when the
    // server list changes — not on every keystroke in the edit dialog.
    val needsPasswordReEntry by produceState(initialValue = emptySet(), key1 = servers) {
      value = if (servers.isNullOrEmpty()) {
        emptySet()
      } else {
        withContext(Dispatchers.Default) {
          try {
            webDavLibrary.undecryptableServerIds()
          } catch (_: IOException) {
            emptySet()
          }
        }
      }
    }
    return WebDavServersViewState(
      servers = servers.orEmpty(),
      needsPasswordReEntry = needsPasswordReEntry,
      dialog = dialogState,
      deleteCandidate = deleteState?.server,
      deleting = deleteState?.deleting == true,
      deleteFailed = deleteState?.failed == true,
      loadFailed = servers == null,
    )
  }

  fun addServer() {
    invalidateDialog()
    dialog.value = WebDavServerDialog(
      existingId = null,
      name = "",
      url = "",
      username = "",
      password = "",
      trustAllCertificates = false,
    )
  }

  fun editServer(server: WebDavServer) {
    invalidateDialog()
    dialog.value = WebDavServerDialog(
      existingId = server.id,
      name = server.name,
      url = server.baseUrl,
      username = server.username,
      password = "",
      trustAllCertificates = server.trustAllCertificates,
    )
  }

  fun dismissDialog() {
    invalidateDialog()
    dialog.value = null
  }

  private fun invalidateDialog() {
    dialogSession++
    connectionGeneration++
  }

  fun updateDialog(update: (WebDavServerDialog) -> WebDavServerDialog) {
    val current = dialog.value ?: return
    if (current.saving) return
    val updated = update(current)
    val credentialsChanged = current.existingId != updated.existingId || current.url != updated.url ||
      current.username != updated.username || current.password != updated.password ||
      current.trustAllCertificates != updated.trustAllCertificates
    if (credentialsChanged) {
      connectionGeneration++
      dialog.value = updated.copy(testing = false, testOutcome = null)
    } else {
      dialog.value = updated
    }
  }

  fun retryLoad() {
    reload.value++
  }

  fun requestDelete(server: WebDavServer) {
    if (deletion.value?.deleting != true) deletion.value = DeleteState(server)
  }

  fun dismissDelete() {
    if (deletion.value?.deleting != true) deletion.value = null
  }

  fun confirmDelete() {
    val candidate = deletion.value ?: return
    if (candidate.deleting) return
    deletion.value = candidate.copy(deleting = true, failed = false)
    scope.launch {
      try {
        webDavLibrary.deleteServer(candidate.server.id)
        deletion.value = null
      } catch (e: CancellationException) {
        deletion.value = candidate
        throw e
      } catch (_: Exception) {
        deletion.value = candidate.copy(failed = true)
      }
    }
  }

  fun testConnection() {
    val current = dialog.value ?: return
    if (current.testing || current.saving) return
    val session = dialogSession
    val generation = ++connectionGeneration
    dialog.value = current.copy(testing = true, testOutcome = null)
    scope.launch {
      val outcome = try {
        val result = if (current.existingId != null && current.password.isBlank()) {
          webDavLibrary.testConnectionWithSavedPassword(
            serverId = current.existingId,
            baseUrl = current.url,
            username = current.username,
            trustAllCertificates = current.trustAllCertificates,
          )
        } else {
          webDavLibrary.testConnection(current.url, current.username, current.password, current.trustAllCertificates)
        }
        when (result) {
          is WebDavProbeResult.Success -> if (result.rangeSupported) WebDavTestOutcome.Success else WebDavTestOutcome.RangeMissing
          WebDavProbeResult.AuthError -> WebDavTestOutcome.AuthError
          WebDavProbeResult.Forbidden -> WebDavTestOutcome.Forbidden
          WebDavProbeResult.CertificateError -> WebDavTestOutcome.CertificateError
          WebDavProbeResult.NetworkError -> WebDavTestOutcome.NetworkError
          is WebDavProbeResult.Other -> WebDavTestOutcome.InvalidAddress
        }
      } catch (e: CancellationException) {
        if (session == dialogSession && generation == connectionGeneration) {
          dialog.update { it?.copy(testing = false) }
        }
        throw e
      } catch (_: Exception) {
        WebDavTestOutcome.InvalidAddress
      }
      if (session == dialogSession && generation == connectionGeneration) {
        dialog.update { it?.copy(testing = false, testOutcome = outcome) }
      }
    }
  }

  fun save() {
    val current = dialog.value ?: return
    if (current.saving) return
    val session = dialogSession
    connectionGeneration++
    dialog.value = current.copy(saving = true, testing = false, testOutcome = null)
    scope.launch {
      val outcome = try {
        webDavLibrary.saveServer(
          name = current.name,
          baseUrl = current.url,
          username = current.username,
          password = current.password.takeIf { it.isNotBlank() },
          trustAllCertificates = current.trustAllCertificates,
          existingId = current.existingId,
        )
        null
      } catch (e: CancellationException) {
        if (session == dialogSession) dialog.update { it?.copy(saving = false) }
        throw e
      } catch (_: IllegalArgumentException) {
        if (current.password.isBlank() && current.existingId == null) {
          WebDavTestOutcome.MissingPassword
        } else {
          WebDavTestOutcome.InvalidAddress
        }
      } catch (_: Exception) {
        WebDavTestOutcome.SaveError
      }
      if (session != dialogSession) return@launch
      if (outcome == null) {
        dismissDialog()
      } else {
        dialog.update { it?.copy(saving = false, testOutcome = outcome) }
      }
    }
  }

  fun browse(server: WebDavServer) {
    navigator.goTo(Destination.WebDavBrowse(server.id))
  }

  fun back() {
    dismissDialog()
    navigator.goBack()
  }

  @AssistedFactory
  interface Factory {
    fun create(origin: Origin): WebDavServersViewModel
  }
}
