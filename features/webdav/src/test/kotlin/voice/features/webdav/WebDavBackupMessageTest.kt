package voice.features.webdav

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import app.cash.molecule.RecompositionMode
import app.cash.molecule.launchMolecule
import app.cash.turbine.test
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import voice.core.webdav.WebDavFailureCause
import kotlin.test.Test
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
class WebDavBackupMessageTest {

  @Test
  @Config(qualifiers = "zh-rCN")
  fun `backup success describes the number of settings in Chinese`() {
    assertMessage(
      WebDavBackupUiState.BackupDone(books = 7, server = "fm", label = null, settings = 15),
      "已备份 7 本 → fm · 已备份 15 项设置",
    )
  }

  @Test
  @Config(qualifiers = "en")
  fun `backup success describes the number of settings in English`() {
    assertMessage(
      WebDavBackupUiState.BackupDone(books = 7, server = "fm", label = null, settings = 15),
      "Backed up 7 → fm · 15 settings backed up",
    )
  }

  @Test
  @Config(qualifiers = "zh-rCN")
  fun `backup success omits settings when none were backed up`() {
    assertMessage(
      WebDavBackupUiState.BackupDone(books = 7, server = "fm", label = null),
      "已备份 7 本 → fm",
    )
  }

  @Test
  @Config(qualifiers = "zh-rCN")
  fun `authentication failure uses the localized auth message`() {
    assertMessage(
      WebDavBackupUiState.Failed(reason = "Authentication failed for http://nas/dav", cause = WebDavFailureCause.Authentication),
      "失败：密码验证失败：若重装过应用，请编辑服务器重新输入密码",
    )
  }

  @Test
  @Config(qualifiers = "zh-rCN")
  fun `access denied failure uses the localized forbidden message`() {
    assertMessage(
      WebDavBackupUiState.Failed(reason = "Access denied by the WebDAV server", cause = WebDavFailureCause.AccessDenied),
      "失败：服务器拒绝访问：请检查账号密码、目录权限、网盘流量或请求频率限制",
    )
  }

  private fun assertMessage(
    state: WebDavBackupUiState,
    expected: String,
  ) = runTest {
    val context = RuntimeEnvironment.getApplication()
    backgroundScope.launchMolecule(RecompositionMode.Immediate) {
      var message: String? = null
      CompositionLocalProvider(
        LocalContext provides context,
        LocalConfiguration provides context.resources.configuration,
      ) {
        message = webDavBackupMessage(state)
      }
      message
    }.test {
      assertEquals(expected, awaitItem())
    }
  }
}
