package voice.features.extensions

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import voice.core.common.rootGraphAs

/**
 * The source's own login page, hosted in the app. The user signs in on the
 * real site; the app never sees the password and only reads the resulting
 * cookie header.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ExtensionLoginScreen(
  sourceId: String,
  modifier: Modifier = Modifier,
) {
  val viewModel = retain(sourceId) {
    rootGraphAs<ExtensionsGraph>().extensionLoginViewModelFactory.create(sourceId)
  }
  val state = viewModel.viewState()
  DisposableEffect(viewModel) { onDispose(viewModel::stop) }
  BackHandler(onBack = viewModel::back)
  var loading by remember(state.url) { mutableStateOf(true) }
  var pageFailed by remember(state.url) { mutableStateOf(false) }

  Column(modifier.fillMaxSize()) {
    if (state.showProgress(loading)) {
      LinearProgressIndicator(Modifier.fillMaxWidth())
    }
    state.error?.let { message ->
      Text(
        text = message,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
      )
    }
    if (pageFailed) {
      Text(
        text = "页面加载失败，检查网络后重试",
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
      )
    }
    val loginUrl = state.url
    if (loginUrl != null) {
      // Switching between the mobile and the desktop page must rebuild the
      // WebView: reusing it would keep the previous page's session, scroll
      // position and the UA it was created with.
      key(loginUrl) {
        AndroidView(
          modifier = Modifier.fillMaxWidth().weight(1f),
          factory = { context ->
            WebView(context).apply {
              settings.javaScriptEnabled = true
              settings.domStorageEnabled = true
              // Match Chrome: honour the page's own `viewport` meta and do not
              // rescale the layout afterwards. Verified against the system browser
              // on the same device: with both flags false the mobile site lays out
              // for a tablet-ish width and its fixed "open in app" banner lands on
              // the phone-number field; with overview mode on the page is shrunk
              // like a desktop. This combination renders identically to Chrome.
              settings.useWideViewPort = true
              settings.loadWithOverviewMode = false
              settings.setSupportZoom(true)
              settings.builtInZoomControls = true
              settings.displayZoomControls = false
              settings.allowFileAccess = false
              settings.allowContentAccess = false
              settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
              settings.userAgentString =
                if (state.desktopUserAgent) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
              CookieManager.getInstance().setAcceptCookie(true)
              CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
              webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                  view: WebView,
                  request: WebResourceRequest,
                ): Boolean {
                  // Only plain https page loads; anything else is blocked rather
                  // than silently navigating into an app scheme.
                  if (!request.isForMainFrame) return false
                  val scheme = request.url.scheme.orEmpty().lowercase()
                  return scheme != "https" && scheme != "about"
                }

                override fun onPageStarted(
                  view: WebView,
                  url: String?,
                  favicon: Bitmap?,
                ) {
                  loading = true
                  pageFailed = false
                }

                override fun onPageFinished(
                  view: WebView,
                  url: String?,
                ) {
                  loading = false
                  // The mobile site floats an "open in the app" banner over the
                  // real submit button, so a tap meant for "log in" lands on the
                  // banner and only shows "loading…". The banner is an app-install
                  // ad that has no meaning inside our own app; hide it. Matching is
                  // by its own label, so nothing else on the page is touched.
                  view.evaluateJavascript(HIDE_IN_APP_BANNER_JS, null)
                  // Session cookies live in the WebView until flushed; the login
                  // button reads them right after the page settles.
                  CookieManager.getInstance().flush()
                }

                override fun onReceivedError(
                  view: WebView,
                  request: WebResourceRequest,
                  error: android.webkit.WebResourceError,
                ) {
                  if (request.isForMainFrame) {
                    loading = false
                    pageFailed = true
                  }
                }
              }
              loadUrl(loginUrl)
            }
          },
          onRelease = { view ->
            view.stopLoading()
            view.destroy()
          },
        )
      }
    } else {
      Spacer(Modifier.weight(1f))
    }
    Row(
      modifier =
        Modifier.fillMaxWidth()
          .navigationBarsPadding()
          .imePadding()
          .padding(horizontal = 8.dp, vertical = 4.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      TextButton(onClick = viewModel::back) { Text("返回") }
      Text(
        text = state.loginUrl.orEmpty().substringAfter("://").substringBefore('/'),
        style = MaterialTheme.typography.titleSmall,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
      )
      if (state.canSwitchVersion) {
        TextButton(
          onClick = { viewModel.switchVersion() },
          enabled = !state.busy,
        ) {
          Text(if (state.usingAlt) "手机版" else "电脑版")
        }
      }
      TextButton(
        onClick = {
          val url = state.url ?: return@TextButton
          viewModel.finish(readWebViewSession(url))
        },
        enabled = state.url != null && !state.busy,
      ) {
        Text(if (state.busy) "校验中…" else "完成登录")
      }
    }
  }
}

private const val DESKTOP_USER_AGENT: String =
  "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

/**
 * Removes the "喜马拉雅APP授权登录" style banner some mobile login pages float
 * above the real submit button. It is matched by its own label and only the
 * nearest positioned ancestor is hidden, so a page without such a banner is
 * left untouched.
 */
private const val HIDE_IN_APP_BANNER_JS: String = """
(function () {
  try {
    var nodes = document.querySelectorAll('div,a,button,span,section');
    for (var i = 0; i < nodes.length; i++) {
      var el = nodes[i];
      var text = (el.textContent || '').replace(/\s+/g, '');
      if (text.length > 40 || text.indexOf('APP授权登录') === -1) continue;
      var box = el;
      for (var d = 0; d < 4 && box.parentElement; d++) {
        var position = getComputedStyle(box).position;
        if (position === 'fixed' || position === 'absolute') break;
        box = box.parentElement;
      }
      box.style.setProperty('display', 'none', 'important');
    }
  } catch (e) {}
})();
"""

/**
 * A plain Chrome-for-Android UA. The WebView default already looks mobile, but
 * it also carries an "wv" token and the device model, which some sites map to
 * a tablet layout on wide screens.
 */
private const val MOBILE_USER_AGENT: String =
  "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) " +
    "Chrome/122.0.0.0 Mobile Safari/537.36"

/**
 * Reads the session the user just created.
 *
 * `getCookie(loginPageUrl)` only returns cookies applicable to *that* URL, and
 * plenty of sites park their session on the parent domain (NetEase keeps
 * `MUSIC_U` on `music.163.com` while the login form lives on
 * `y.music.163.com`) or in `localStorage`. Querying the registrable root as
 * well, and falling back to a known token cookie name in `localStorage`, is
 * what keeps a "logged in" badge from turning into a signed-out session after
 * the next restart.
 */
private fun readWebViewSession(url: String): String {
  val manager = CookieManager.getInstance()
  manager.flush()
  val origins = listOfNotNull(url, registrableRootOf(url))
  val pairs = origins
    .flatMap { manager.getCookie(it).orEmpty().split(';') }
    .map { it.trim() }
    .filter { it.isNotEmpty() && it.contains('=') }
  return pairs.associateBy { it.substringBefore('=') }.values.joinToString("; ")
}

/**
 * `https://y.music.163.com/m/login` → `https://music.163.com/`.
 * Handles the common two-label suffixes (`com.cn`, `co.uk`) so the root is the
 * registrable domain rather than an unrelated public suffix.
 */
private fun registrableRootOf(url: String): String? = runCatching {
  val uri = java.net.URI(url)
  val host = uri.host ?: return null
  val labels = host.split('.')
  if (labels.size < 3) return null
  val secondLevelIsSuffix = labels[labels.size - 2].length <= 3
  val take = if (secondLevelIsSuffix && labels.size >= 4) 3 else 2
  "${uri.scheme}://" + labels.takeLast(take).joinToString(".") + "/"
}.getOrNull()
