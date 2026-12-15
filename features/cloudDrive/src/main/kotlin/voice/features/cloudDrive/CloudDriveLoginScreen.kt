package voice.features.cloudDrive

import android.annotation.SuppressLint
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import voice.core.common.rootGraphAs
import voice.core.strings.R as StringsR

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun CloudDriveLoginScreen(
  providerId: String,
  modifier: Modifier = Modifier,
) {
  val viewModel = retain(providerId) { rootGraphAs<CloudDriveGraph>().cloudDriveLoginFactory.create(providerId) }
  val state = viewModel.viewState()
  val provider = viewModel.provider
  val webSession = remember(provider) { provider?.webAuth?.let(::CloudDriveWebSession) }
  var blocked by remember { mutableStateOf(false) }
  var loading by remember { mutableStateOf(true) }
  var pageFailed by remember { mutableStateOf(false) }
  var webView by remember { mutableStateOf<WebView?>(null) }
  DisposableEffect(viewModel) { onDispose(viewModel::stop) }
  BackHandler(onBack = viewModel::back)
  CloudDriveScaffold(cloudDriveName(provider, providerId), viewModel::back, modifier) { padding ->
    Column(Modifier.padding(padding).fillMaxSize()) {
      Text(stringResource(StringsR.string.cloud_drive_login_hint), Modifier.padding(16.dp))
      state.error?.let { CloudDriveErrorText(it) }
      if (blocked) Text(stringResource(StringsR.string.cloud_drive_web_blocked), Modifier.padding(horizontal = 16.dp))
      if (pageFailed) CloudDriveErrorText(CloudDriveError.Network)
      TextButton(
        enabled = provider != null && webSession != null && !state.busy,
        onClick = {
          provider?.loginUrl?.takeIf { webSession?.allowed(it) == true }?.let { webView?.loadUrl(it) }
        },
        modifier = Modifier.padding(horizontal = 16.dp),
      ) { Text(stringResource(StringsR.string.cloud_drive_retry)) }
      Button(
        enabled = provider != null && webSession != null && !state.busy,
        onClick = { webSession?.let { viewModel.finish(it.cookie()) } },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      ) {
        Text(stringResource(if (state.busy) StringsR.string.cloud_drive_logging_in else StringsR.string.cloud_drive_finish_login))
      }
      if (state.busy || loading) LinearProgressIndicator(Modifier.fillMaxWidth())
      if (provider != null && webSession != null && webSession.allowed(provider.loginUrl)) {
        AndroidView(
          modifier = Modifier.fillMaxWidth().weight(1f),
          factory = { context ->
            WebView(context).apply {
              webView = this
              settings.useWideViewPort = true
              settings.loadWithOverviewMode = true
              settings.setSupportZoom(true)
              settings.builtInZoomControls = true
              settings.displayZoomControls = false
              settings.javaScriptEnabled = true
              settings.domStorageEnabled = true
              settings.userAgentString = provider.userAgent
              settings.allowFileAccess = false
              settings.allowContentAccess = false
              settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
              settings.setSupportMultipleWindows(false)
              CookieManager.getInstance().setAcceptCookie(true)
              CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
              webChromeClient = CloudDriveLoginChromeClient()
              webViewClient = CloudDriveLoginWebViewClient(
                allowed = webSession::allowed,
                loadingChanged = { loading = it },
                blockedChanged = { blocked = it },
                failedChanged = { pageFailed = it },
              )
              if (providerId == "baidu") {
                doOnLayout {
                  setInitialScale(baiduLoginScale(width, resources.displayMetrics.density))
                  loadUrl(provider.loginUrl)
                }
              } else {
                loadUrl(provider.loginUrl)
              }
            }
          },
          onReset = null,
          onRelease = { view ->
            if (webView === view) webView = null
            view.stopLoading()
            view.destroy()
          },
        )
      }
    }
  }
}

// Baidu centers a fixed-width desktop dialog including the illustration beside the form.
internal fun baiduLoginScale(
  widthPx: Int,
  density: Float,
): Int {
  val dialogWidthCssPx = 760
  return (100 * minOf(widthPx.toFloat() / dialogWidthCssPx, density)).toInt().coerceAtLeast(1)
}
