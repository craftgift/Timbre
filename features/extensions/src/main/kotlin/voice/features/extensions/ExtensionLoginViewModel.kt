package voice.features.extensions

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.extension.ExtensionAuthService
import voice.navigation.Navigator
import voice.core.strings.R as StringsR

data class ExtensionLoginViewState(
  val loginUrl: String? = null,
  /** Desktop variant of the same login, when the source declares one. */
  val altUrl: String? = null,
  val usingAlt: Boolean = false,
  val desktop: Boolean = false,
  val loading: Boolean = true,
  val busy: Boolean = false,
  /** Set when the source declares no login page at all. */
  val unsupported: Boolean = false,
  val error: String? = null,
) {
  /** What the WebView should load right now. */
  val url: String? get() = if (usingAlt) altUrl ?: loginUrl else loginUrl

  /** Desktop UA is used for the desktop page, otherwise the source decides. */
  val desktopUserAgent: Boolean get() = if (usingAlt) true else desktop

  val canSwitchVersion: Boolean
    get() = !altUrl.isNullOrBlank() && altUrl != loginUrl

  internal fun showProgress(pageLoading: Boolean): Boolean = loading || busy || (url != null && pageLoading)
}

/**
 * Opens one source's own login page inside the app's WebView and hands the
 * resulting session to [ExtensionAuthService]. The password never reaches this
 * class; only the cookie header of the finished WebView session does.
 */
@AssistedInject
class ExtensionLoginViewModel(
  private val application: Application,
  private val authService: ExtensionAuthService,
  private val navigator: Navigator,
  dispatcherProvider: DispatcherProvider,
  @Assisted
  private val sourceId: String,
) {

  private val scope = MainScope(dispatcherProvider)
  private val state = MutableStateFlow(ExtensionLoginViewState())
  private var loginJob: Job? = null
  private var leaving = false

  init {
    scope.launch {
      try {
        val profile = authService.profile(sourceId)
        state.value = if (!profile.supportsLogin) {
          state.value.copy(
            loading = false,
            unsupported = true,
            error = application.getString(StringsR.string.extensions_login_unavailable),
          )
        } else {
          state.value.copy(
            loading = false,
            loginUrl = profile.loginUrl,
            altUrl = profile.loginAltUrl,
            desktop = profile.loginDesktop,
          )
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        state.value = state.value.copy(
          loading = false,
          error = e.message ?: application.getString(StringsR.string.extensions_login_profile_failed),
        )
      }
    }
  }

  @Composable
  fun viewState(): ExtensionLoginViewState {
    val current by state.collectAsState()
    return current
  }

  /** Called with the Cookie header of the WebView session the user produced. */
  fun finish(cookieHeader: String) {
    val current = state.value
    val page = current.url
    if (leaving || current.busy || page == null) return
    if (cookieHeader.isBlank()) {
      state.value = current.copy(error = application.getString(StringsR.string.extensions_login_not_ready))
      return
    }
    state.value = current.copy(busy = true, error = null)
    loginJob = scope.launch {
      try {
        val _ = authService.completeLogin(sourceId, page, cookieHeader)
        if (isActive) back()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (isActive) state.value = state.value.copy(busy = false, error = e.loginMessage())
      }
    }
  }

  /**
   * Switches between the mobile and the desktop login page. Some sites float an
   * "open in app" banner over the mobile form; the desktop page of the same
   * account usually works, so the user gets a one-tap way out.
   */
  fun switchVersion() {
    val current = state.value
    if (!current.canSwitchVersion || current.busy) return
    state.value = current.copy(usingAlt = !current.usingAlt, error = null)
  }

  /**
   * QuickJS wraps script errors with an `Error:` prefix and a `at checkLogin
   * (source.js:12:56)` tail. The source author's own sentence is the only part
   * a user can act on, so everything else is stripped here.
   */
  private fun Exception.loginMessage(): String {
    val text = message.orEmpty()
      .lineSequence()
      .firstOrNull { it.isNotBlank() }
      .orEmpty()
      .removePrefix("Error: ")
      .replace(Regex("""\s+at\s+[^\s(]+\s*\(.*$"""), "")
      .trim()
    return text.ifEmpty { application.getString(StringsR.string.extensions_login_verify_failed) }
  }

  fun stop() {
    loginJob?.cancel()
    loginJob = null
    state.value = state.value.copy(busy = false)
  }

  fun back() {
    if (leaving) return
    leaving = true
    stop()
    navigator.goBack()
  }

  @AssistedFactory
  interface Factory {
    fun create(sourceId: String): ExtensionLoginViewModel
  }
}
