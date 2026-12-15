package voice.features.cloudDrive

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import voice.core.common.rootGraphAs
import voice.core.data.isAudioFileName
import voice.core.ui.icons.VoiceIcons
import voice.navigation.Origin
import voice.core.strings.R as StringsR

@Composable
fun CloudDriveBrowseScreen(
  accountId: String,
  origin: Origin,
  modifier: Modifier = Modifier,
  folderId: String? = null,
  folderName: String? = null,
) {
  val viewModel = retain(accountId, origin, folderId) { rootGraphAs<CloudDriveGraph>().cloudDriveBrowseFactory.create(accountId, origin) }
  val rootName = folderName ?: cloudDriveName(viewModel.provider, accountId.substringBefore(':'))
  DisposableEffect(viewModel, rootName, folderId) {
    viewModel.start(rootName, folderId)
    onDispose(viewModel::stop)
  }
  val state = viewModel.viewState()
  BackHandler(onBack = viewModel::back)
  Scaffold(
    modifier = modifier,
    topBar = {
      TopAppBar(
        title = { Text(state.path.lastOrNull()?.name ?: rootName) },
        actions = {
          if (state.busy) {
            CircularProgressIndicator(Modifier.padding(horizontal = 12.dp).size(24.dp))
          } else if (state.error == null) {
            IconButton(onClick = viewModel::retry, enabled = !state.loading && state.path.isNotEmpty()) {
              Icon(VoiceIcons.Sync, stringResource(StringsR.string.cloud_drive_refresh_folder))
            }
          }
        },
        navigationIcon = {
          IconButton(onClick = viewModel::back) {
            Icon(VoiceIcons.ArrowBack, stringResource(StringsR.string.cloud_drive_up))
          }
        },
      )
    },
    bottomBar = {
      // A folder that already sits on the shelf has nothing to add.
      if (!state.alreadyMapped) {
        FilledTonalButton(
          onClick = viewModel::mapFolder,
          enabled = !state.loading && !state.busy && state.error == null && state.path.isNotEmpty(),
          modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
        ) {
          Text(stringResource(StringsR.string.cloud_drive_import))
        }
      }
    },
  ) { padding ->
    when {
      state.loading -> CircularProgressIndicator(Modifier.padding(padding).padding(24.dp))
      state.error != null -> Column(Modifier.padding(padding)) {
        CloudDriveErrorText(state.error)
        TextButton(onClick = if (state.error == CloudDriveError.Authentication) viewModel::login else viewModel::retry) {
          Text(
            stringResource(
              if (state.error ==
                CloudDriveError.Authentication
              ) {
                StringsR.string.cloud_drive_login_again
              } else {
                StringsR.string.cloud_drive_retry
              },
            ),
          )
        }
      }
      else -> LazyColumn(contentPadding = padding) {
        item { Text(stringResource(StringsR.string.cloud_drive_import_hint), Modifier.padding(16.dp)) }
        if (state.entries.isEmpty()) {
          item {
            Text(stringResource(StringsR.string.cloud_drive_empty), Modifier.padding(16.dp))
          }
        }
        items(state.entries, key = { it.id }) { entry ->
          ListItem(
            modifier = Modifier.clickable(enabled = (entry.isDirectory || entry.name.isAudioFileName()) && !state.busy) {
              viewModel.open(entry)
            },
            leadingContent = { Icon(if (entry.isDirectory) VoiceIcons.Folder else VoiceIcons.AudioFile, contentDescription = null) },
            content = { Text(entry.name) },
          )
        }
      }
    }
  }
}
