package voice.features.cloudDrive

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import voice.core.cloudDrive.CloudDriveAccount
import voice.core.cloudDrive.CloudDriveAuthenticationException
import voice.core.cloudDrive.CloudDriveLibrary
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import java.io.IOException

enum class CloudDriveError { Authentication, Network }

data class CloudDriveSettingsState(
  val accounts: List<CloudDriveAccount> = emptyList(),
  val storageUnavailable: Boolean = false,
  val busy: Boolean = false,
  val error: CloudDriveError? = null,
)

@AssistedInject
class CloudDriveSettingsViewModel(
  private val library: CloudDriveLibrary,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
  @Assisted private val origin: Origin,
) {
  private val scope = MainScope(dispatcherProvider)
  private val status = MutableStateFlow(CloudDriveSettingsState())
  private val readAttempt = MutableStateFlow(0)
  private var job: Job? = null
  private var generation = 0L
  val providers get() = library.providers

  @Composable
  fun viewState(): CloudDriveSettingsState {
    // accounts() builds a new flow on every call and collectAsState keys on the
    // flow instance, so without remember every recomposition would restart the
    // store subscription.
    val attempt by readAttempt.collectAsState()
    val snapshot by remember(attempt) {
      library.accounts().map { CloudDriveSettingsState(accounts = it) }.catch { error ->
        if (error !is IOException) throw error
        emit(CloudDriveSettingsState(storageUnavailable = true))
      }
    }.collectAsState(initial = CloudDriveSettingsState())
    val state by status.collectAsState()
    return state.copy(accounts = snapshot.accounts, storageUnavailable = snapshot.storageUnavailable)
  }

  fun retryRead() = readAttempt.update { it + 1 }

  fun openProvider(providerId: String) {
    navigator.goTo(Destination.CloudDriveSettings(providerId, origin))
  }

  fun login(providerId: String) {
    navigator.goTo(Destination.CloudDriveLogin(providerId, origin))
  }

  fun browse(providerId: String) = perform {
    val account = library.accounts().first().firstOrNull { it.providerId == providerId }
    currentCoroutineContext().ensureActive()
    if (account == null) login(providerId) else navigator.goTo(Destination.CloudDriveBrowse(account.id, origin))
  }

  fun logout(accountId: String) = perform(cancelOnStop = false) { library.logout(accountId) }

  private fun perform(
    cancelOnStop: Boolean = true,
    action: suspend () -> Unit,
  ) {
    if (status.value.busy) return
    val current = ++generation
    status.update { it.copy(busy = true, error = null) }
    val operation = scope.launch {
      try {
        action()
      } catch (error: CancellationException) {
        throw error
      } catch (_: CloudDriveAuthenticationException) {
        if (current == generation) status.update { it.copy(error = CloudDriveError.Authentication) }
      } catch (_: Exception) {
        if (current == generation) status.update { it.copy(error = CloudDriveError.Network) }
      } finally {
        if (current == generation) status.update { it.copy(busy = false) }
      }
    }
    job = operation.takeIf { cancelOnStop }
  }

  fun stop() {
    generation++
    job?.cancel()
    status.update { it.copy(busy = false) }
  }

  fun back() {
    stop()
    navigator.goBack()
  }

  @AssistedFactory
  interface Factory {
    fun create(origin: Origin): CloudDriveSettingsViewModel
  }
}

@AssistedInject
class CloudDriveLoginViewModel(
  private val library: CloudDriveLibrary,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
  @Assisted private val providerId: String,
) {
  private val scope = MainScope(dispatcherProvider)
  private val state = MutableStateFlow(CloudDriveSettingsState())
  private var job: Job? = null
  private var generation = 0L
  val provider get() = library.providers.firstOrNull { it.id == providerId }

  @Composable
  fun viewState(): CloudDriveSettingsState = state.collectAsState().value

  fun finish(cookie: String) {
    if (state.value.busy) return
    if (cookie.isBlank()) {
      state.update { it.copy(error = CloudDriveError.Authentication) }
      return
    }
    val current = ++generation
    state.update { it.copy(busy = true, error = null) }
    job = scope.launch {
      try {
        val _ = library.login(providerId, cookie)
        currentCoroutineContext().ensureActive()
        if (current == generation) navigator.goBack()
      } catch (error: CancellationException) {
        throw error
      } catch (_: CloudDriveAuthenticationException) {
        if (current == generation) state.update { it.copy(error = CloudDriveError.Authentication) }
      } catch (_: Exception) {
        if (current == generation) state.update { it.copy(error = CloudDriveError.Network) }
      } finally {
        if (current == generation) state.update { it.copy(busy = false) }
      }
    }
  }

  fun stop() {
    generation++
    job?.cancel()
    state.update { it.copy(busy = false) }
  }

  fun back() {
    stop()
    navigator.goBack()
  }

  @AssistedFactory
  interface Factory {
    fun create(providerId: String): CloudDriveLoginViewModel
  }
}
