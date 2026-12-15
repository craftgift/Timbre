package voice.features.cloudDrive

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import voice.core.cloudDrive.CloudDriveProvider
import voice.core.common.rootGraphAs
import voice.core.ui.icons.VoiceIcons
import voice.navigation.Origin
import voice.core.strings.R as StringsR

@Composable
fun CloudDrivesScreen(
  origin: Origin,
  modifier: Modifier = Modifier,
) {
  val viewModel = retain(origin) { rootGraphAs<CloudDriveGraph>().cloudDriveSettingsFactory.create(origin) }
  val state = viewModel.viewState()
  DisposableEffect(viewModel) { onDispose(viewModel::stop) }
  CloudDriveScaffold(stringResource(StringsR.string.cloud_drive_title), viewModel::back, modifier) { padding ->
    LazyColumn(contentPadding = padding) {
      if (state.storageUnavailable) {
        item { CloudDriveStorageError(viewModel::retryRead) }
        return@LazyColumn
      }
      items(viewModel.providers, key = { it.id }) { provider ->
        val account = state.accounts.firstOrNull { it.providerId == provider.id }
        ListItem(
          modifier = Modifier.clickable { viewModel.openProvider(provider.id) },
          leadingContent = { Icon(VoiceIcons.Folder, contentDescription = null) },
          content = { Text(cloudDriveName(provider, provider.id)) },
          supportingContent = {
            Text(
              if (account == null) {
                stringResource(StringsR.string.cloud_drive_not_logged_in)
              } else {
                stringResource(StringsR.string.cloud_drive_logged_in, account.name)
              },
            )
          },
        )
      }
    }
  }
}

@Composable
fun CloudDriveSettingsScreen(
  providerId: String,
  origin: Origin,
  modifier: Modifier = Modifier,
) {
  val viewModel = retain(providerId, origin) { rootGraphAs<CloudDriveGraph>().cloudDriveSettingsFactory.create(origin) }
  val state = viewModel.viewState()
  val account = state.accounts.firstOrNull { it.providerId == providerId }
  val provider = viewModel.providers.firstOrNull { it.id == providerId }
  val available = provider != null
  DisposableEffect(viewModel) { onDispose(viewModel::stop) }
  CloudDriveScaffold(cloudDriveName(provider, providerId), viewModel::back, modifier) { padding ->
    Column(Modifier.padding(padding)) {
      if (state.storageUnavailable) {
        CloudDriveStorageError(viewModel::retryRead)
        return@Column
      }
      ListItem(
        modifier = Modifier.clickable(enabled = available && !state.busy) { viewModel.login(providerId) },
        leadingContent = { Icon(VoiceIcons.LockOpen, contentDescription = null) },
        content = {
          Text(stringResource(if (account == null) StringsR.string.cloud_drive_login else StringsR.string.cloud_drive_login_again))
        },
        supportingContent = {
          Text(
            if (account == null) {
              stringResource(StringsR.string.cloud_drive_not_logged_in)
            } else {
              stringResource(StringsR.string.cloud_drive_logged_in, account.name)
            },
          )
        },
      )
      ListItem(
        modifier = Modifier.clickable(enabled = available && !state.busy) { viewModel.browse(providerId) },
        leadingContent = { Icon(VoiceIcons.Folder, contentDescription = null) },
        content = { Text(stringResource(StringsR.string.cloud_drive_import)) },
      )
      if (account != null) {
        TextButton(
          enabled = !state.busy,
          onClick = {
            provider?.webAuth?.let { CloudDriveWebSession(it).clear() }
            viewModel.logout(account.id)
          },
          modifier = Modifier.padding(horizontal = 16.dp),
        ) { Text(stringResource(StringsR.string.cloud_drive_logout)) }
      }
      if (state.busy) CircularProgressIndicator(Modifier.padding(24.dp))
      state.error?.let { CloudDriveErrorText(it) }
    }
  }
}

@Composable
private fun CloudDriveStorageError(retry: () -> Unit) {
  Column(Modifier.padding(16.dp)) {
    Text(stringResource(StringsR.string.cloud_drive_storage_unavailable))
    TextButton(onClick = retry) { Text(stringResource(StringsR.string.cloud_drive_retry)) }
  }
}

@Composable
internal fun cloudDriveName(
  provider: CloudDriveProvider?,
  providerId: String,
): String = provider?.displayNameRes?.let { stringResource(it) } ?: providerId

@Composable
internal fun CloudDriveScaffold(
  title: String,
  back: () -> Unit,
  modifier: Modifier = Modifier,
  content: @Composable (PaddingValues) -> Unit,
) {
  Scaffold(
    modifier = modifier,
    topBar = {
      TopAppBar(
        title = { Text(title) },
        navigationIcon = {
          IconButton(onClick = back) {
            Icon(VoiceIcons.ArrowBack, contentDescription = stringResource(StringsR.string.common_action_close))
          }
        },
      )
    },
    content = content,
  )
}

@Composable
internal fun CloudDriveErrorText(error: CloudDriveError) {
  Text(
    stringResource(
      if (error ==
        CloudDriveError.Authentication
      ) {
        StringsR.string.cloud_drive_auth_error
      } else {
        StringsR.string.cloud_drive_error
      },
    ),
    modifier = Modifier.padding(16.dp),
  )
}
