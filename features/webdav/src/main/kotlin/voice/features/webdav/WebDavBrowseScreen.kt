package voice.features.webdav

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import voice.core.common.rootGraphAs
import voice.core.ui.icons.VoiceIcons
import voice.core.webdav.decodeWebDavPathSegment
import voice.navigation.Destination
import voice.navigation.NavEntryProvider
import voice.navigation.Origin
import voice.core.strings.R as StringsR

@ContributesTo(AppScope::class)
interface WebDavBrowseGraph {
  val webDavBrowseViewModelFactory: WebDavBrowseViewModel.Factory
}

@ContributesTo(AppScope::class)
interface WebDavBrowseProvider {

  @Provides
  @IntoSet
  fun webDavBrowseNavEntryProvider(): NavEntryProvider<*> = NavEntryProvider<Destination.WebDavBrowse> { key ->
    NavEntry(key) {
      WebDavBrowseScreen(serverId = key.serverId, origin = key.origin, folderUrl = key.folderUrl)
    }
  }
}

@Composable
fun WebDavBrowseScreen(
  serverId: String,
  origin: Origin,
  folderUrl: String? = null,
) {
  val viewModel = retain(serverId, origin.name, folderUrl) {
    rootGraphAs<WebDavBrowseGraph>()
      .webDavBrowseViewModelFactory
      .create(serverId, origin)
  }
  LaunchedEffect(viewModel, folderUrl) { viewModel.start(folderUrl) }
  val viewState = viewModel.viewState()
  WebDavBrowseImportLifecycle(viewModel)
  BackHandler(enabled = viewState.importing, onBack = viewModel::back)
  WebDavBrowseView(
    viewState = viewState,
    listener = viewModel,
  )
}

@Composable
internal fun WebDavBrowseImportLifecycle(viewModel: WebDavBrowseViewModel) {
  DisposableEffect(viewModel) {
    onDispose(viewModel::stop)
  }
}

@Composable
private fun WebDavBrowseView(
  viewState: WebDavBrowseViewState,
  listener: WebDavBrowseViewModel,
) {
  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Text(browseTitle(viewState.path, viewState.serverName, viewState.isRoot))
        },
        navigationIcon = {
          IconButton(onClick = listener::back) {
            Icon(imageVector = VoiceIcons.ArrowBack, contentDescription = stringResource(StringsR.string.common_action_close))
          }
        },
        actions = {
          if (viewState.importing) CircularProgressIndicator(Modifier.size(24.dp))
          IconButton(onClick = listener::up, enabled = !viewState.importing) {
            Icon(imageVector = VoiceIcons.ChevronLeft, contentDescription = stringResource(StringsR.string.webdav_browse_up))
          }
        },
      )
    },
    bottomBar = {
      Column(
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        // A folder that already sits on the shelf has nothing to add. Only
        // browsing from the settings entry can reach a folder that is not.
        if (!viewState.alreadyMapped) {
          val canImport = !viewState.loading && !viewState.importing &&
            viewState.error == null && viewState.path.isNotBlank()
          FilledTonalButton(
            onClick = listener::mapFolder,
            enabled = canImport,
            modifier = Modifier.fillMaxWidth(),
          ) {
            Text(stringResource(StringsR.string.webdav_map_folder))
          }
        }
      }
    },
  ) { contentPadding ->
    when {
      viewState.loading -> {
        CircularProgressIndicator(
          modifier = Modifier.padding(contentPadding).padding(32.dp),
        )
      }
      viewState.error != null -> {
        Column(Modifier.padding(contentPadding).padding(24.dp)) {
          Text(
            if (viewState.error == WebDavBrowseError.Auth) {
              stringResource(StringsR.string.webdav_error_auth)
            } else {
              stringResource(StringsR.string.webdav_error)
            },
          )
          TextButton(onClick = listener::retry) {
            Text(stringResource(StringsR.string.cloud_drive_retry))
          }
        }
      }
      else -> {
        LazyColumn(contentPadding = contentPadding) {
          if (viewState.entries.isEmpty()) {
            item {
              Text(stringResource(StringsR.string.cloud_drive_empty), Modifier.padding(16.dp))
            }
          }
          items(viewState.entries, key = { it.url }) { entry ->
            ListItem(
              modifier = Modifier.clickable(enabled = !viewState.importing) { listener.open(entry) },
              leadingContent = {
                Icon(
                  imageVector = if (entry.isDirectory) VoiceIcons.Folder else VoiceIcons.AudioFile,
                  contentDescription = null,
                )
              },
              supportingContent = {
                val attachments = buildList {
                  if (entry.hasLyrics) add(stringResource(StringsR.string.webdav_browse_lyrics))
                  if (entry.hasCover) add(stringResource(StringsR.string.webdav_browse_cover))
                }
                if (attachments.isNotEmpty()) Text(attachments.joinToString(" · "))
              },
            ) {
              Text(entry.name)
            }
          }
        }
      }
    }
  }
}

/** Folder names may contain non-ASCII characters, so show decoded segments instead of raw escapes. */
internal fun browseTitle(
  path: String,
  serverName: String,
  isRoot: Boolean = false,
): String {
  if (isRoot || path.isBlank()) return serverName
  val segment = path.trimEnd('/').substringAfterLast('/').ifBlank { return serverName }
  return decodeWebDavPathSegment(segment)
}
