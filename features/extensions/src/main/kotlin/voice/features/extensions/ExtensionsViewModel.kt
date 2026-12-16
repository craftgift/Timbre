package voice.features.extensions

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.extension.ExtensionAccount
import voice.core.extension.ExtensionAuthService
import voice.core.extension.ExtensionInstallException
import voice.core.extension.ExtensionManager
import voice.core.extension.InstalledExtensionPackage
import voice.navigation.Destination
import voice.navigation.Navigator
import voice.navigation.Origin
import voice.core.strings.R as StringsR

data class ExtensionSourceUi(
  val sourceId: String,
  val name: String,
  val capabilities: List<String>,
  val enabled: Boolean,
  /** Nickname of the verified login, or null when the source is signed out. */
  val nickname: String? = null,
) {
  /**
   * Show the login entry only where it can lead somewhere: the package
   * declared the `login` capability, or this source already has a session.
   * Sources without a login contract used to get a button that only ever
   * opened a page saying "this source offers no login".
   */
  val canLogin: Boolean get() = "login" in capabilities || nickname != null
}

data class ExtensionPackageUi(
  val manifestId: String,
  val name: String,
  val version: String,
  val author: String,
  val description: String,
  val sources: List<ExtensionSourceUi>,
  val expanded: Boolean,
)

data class ExtensionsViewState(
  val packages: List<ExtensionPackageUi>,
  val showUrlDialog: Boolean,
  val urlInput: String,
  val busy: Boolean,
  val message: String?,
  val uninstallManifestId: String? = null,
)

@AssistedInject
class ExtensionsViewModel(
  private val application: Application,
  private val extensionManager: ExtensionManager,
  private val authService: ExtensionAuthService,
  dispatcherProvider: DispatcherProvider,
  private val navigator: Navigator,
  @Assisted
  private val origin: Origin,
) {

  private val scope = MainScope(dispatcherProvider)

  private val showUrlDialog = MutableStateFlow(false)
  private val urlInput = MutableStateFlow("")
  private val busy = MutableStateFlow(false)
  private val message = MutableStateFlow<String?>(null)
  private val uninstallCandidate = MutableStateFlow<String?>(null)

  @Composable
  fun viewState(): ExtensionsViewState {
    val packages by extensionManager.packagesStore().data.collectAsState(initial = emptyList())
    val showUrl by showUrlDialog.collectAsState()
    val url by urlInput.collectAsState()
    val busyState by busy.collectAsState()
    val messageState by message.collectAsState()
    val uninstallState by uninstallCandidate.collectAsState()
    val accounts by authService.accounts.collectAsState()
    return ExtensionsViewState(
      packages = packages.map { it.toUi(accounts) },
      showUrlDialog = showUrl,
      urlInput = url,
      busy = busyState,
      message = messageState,
      uninstallManifestId = uninstallState,
    )
  }

  fun onLoginClick(sourceId: String) {
    navigator.goTo(Destination.ExtensionLogin(sourceId = sourceId, origin = origin))
  }

  fun openSourceUrl() {
    navigator.goTo(Destination.Website(SOURCE_URL))
  }

  fun onLogoutClick(sourceId: String) {
    scope.launch {
      runCatching { authService.logout(sourceId) }
        .onFailure {
          message.value = application.getString(
            StringsR.string.extensions_logout_failed,
            it.message ?: application.getString(StringsR.string.extensions_unknown_error),
          )
        }
    }
  }

  fun onFilePicked(uri: Uri) {
    runBusy {
      try {
        val manifest = extensionManager.installFromUri(uri)
        message.value = null
        announce(manifest)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        message.value = e.userMessage()
      }
    }
  }

  fun showUrlDialog() {
    showUrlDialog.value = true
  }

  fun dismissUrlDialog() {
    showUrlDialog.value = false
  }

  fun updateUrlInput(value: String) {
    urlInput.value = value
  }

  fun importFromUrl() {
    val url = urlInput.value.trim()
    if (url.isEmpty()) return
    showUrlDialog.value = false
    runBusy {
      try {
        val manifest = extensionManager.installFromUrl(url)
        urlInput.value = ""
        message.value = null
        announce(manifest)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        message.value = e.userMessage()
      }
    }
  }

  fun setSourceEnabled(
    sourceId: String,
    enabled: Boolean,
  ) {
    scope.launch {
      extensionManager.setSourceEnabled(sourceId, enabled)
    }
  }

  fun toggleExpanded(manifestId: String) {
    scope.launch { extensionManager.togglePackageExpanded(manifestId) }
  }

  /** Commits a drag result: the new order of sources inside one package. */
  fun onSourceReorder(
    manifestId: String,
    orderedSourceIds: List<String>,
  ) {
    scope.launch { extensionManager.setSourceOrder(manifestId, orderedSourceIds) }
  }

  /** Commits a drag result: the new order of packages. */
  fun onPackageReorder(orderedManifestIds: List<String>) {
    scope.launch { extensionManager.setPackageOrder(orderedManifestIds) }
  }

  fun requestUninstall(manifestId: String) {
    uninstallCandidate.value = manifestId
  }

  fun dismissUninstall() {
    uninstallCandidate.value = null
  }

  fun confirmUninstall() {
    val manifestId = uninstallCandidate.value ?: return
    uninstallCandidate.value = null
    runBusy {
      try {
        extensionManager.uninstall(manifestId)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        message.value = e.userMessage()
      }
    }
  }

  fun dismissMessage() {
    message.value = null
  }

  fun back() {
    navigator.goBack()
  }

  private fun announce(manifest: voice.core.extension.engine.ExtensionManifest) {
    message.value = application.getString(
      StringsR.string.extensions_imported,
      manifest.name,
      manifest.version,
      manifest.sources.size,
    )
  }

  private fun runBusy(block: suspend () -> Unit) {
    if (busy.value) return
    busy.value = true
    scope.launch {
      try {
        block()
      } finally {
        busy.value = false
      }
    }
  }

  private fun Exception.userMessage(): String = (this as? ExtensionInstallException)?.message
    ?: application.getString(
      StringsR.string.extensions_import_failed,
      message ?: application.getString(StringsR.string.extensions_unknown_error),
    )

  private fun InstalledExtensionPackage.toUi(accounts: Map<String, ExtensionAccount>): ExtensionPackageUi {
    val ordered = orderedSources()
    return ExtensionPackageUi(
      manifestId = manifest.id,
      name = manifest.name,
      version = manifest.version,
      author = manifest.author,
      description = manifest.description,
      sources = ordered.map { meta ->
        ExtensionSourceUi(
          sourceId = meta.id,
          name = meta.name.ifBlank { meta.id },
          capabilities = meta.capabilities,
          enabled = isSourceEnabled(meta.id),
          nickname = accounts[meta.id]?.nickname,
        )
      },
      expanded = expanded,
    )
  }

  @AssistedFactory
  interface Factory {
    fun create(origin: Origin): ExtensionsViewModel
  }

  companion object {
    const val SOURCE_URL = "https://pan.quark.cn/s/b7d1d2430fbc"
  }
}
