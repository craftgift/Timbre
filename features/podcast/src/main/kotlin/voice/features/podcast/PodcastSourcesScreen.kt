package voice.features.podcast

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import voice.core.common.rootGraphAs
import voice.core.podcast.PodcastEpisode
import voice.core.podcast.PodcastFeed
import voice.core.podcast.PodcastFolder
import voice.core.podcast.PodcastIds
import voice.core.podcast.inPodcastFolder
import voice.core.podcast.uncategorised
import voice.core.ui.icons.VoiceIcons
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import voice.core.strings.R as StringsR

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PodcastSourcesScreen() {
  val viewModel = retain {
    rootGraphAs<PodcastGraph>().podcastSourcesViewModel
  }
  val state = viewModel.viewState()
  val snackbarHostState = remember { SnackbarHostState() }

  val openFileLauncher = rememberLauncherForActivityResult(
    contract = ActivityResultContracts.OpenDocument(),
  ) { uri ->
    if (uri != null) {
      viewModel.importFromUri(uri)
    }
  }

  LaunchedEffect(state.snackbarMessage) {
    val msg = state.snackbarMessage ?: return@LaunchedEffect
    snackbarHostState.showSnackbar(msg)
    viewModel.consumeSnackbar()
  }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(StringsR.string.podcast_title)) },
        navigationIcon = {
          IconButton(onClick = viewModel::back) {
            Icon(
              imageVector = VoiceIcons.ArrowBack,
              contentDescription = stringResource(StringsR.string.common_action_close),
            )
          }
        },
      )
    },
    snackbarHost = {
      SnackbarHost(snackbarHostState) { data ->
        // The default snackbar container is the light "inverse" surface, which
        // read as a white block on this dark screen; match the app's surface
        // palette like the shelf and search screens do.
        Snackbar(
          modifier = Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .border(
              width = 1.dp,
              color = MaterialTheme.colorScheme.outlineVariant,
              shape = MaterialTheme.shapes.large,
            ),
          shape = MaterialTheme.shapes.large,
          containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
          Text(data.visuals.message)
        }
      }
    },
  ) { contentPadding ->
    LazyColumn(
      modifier = Modifier
        .fillMaxSize()
        .padding(contentPadding),
    ) {
      if (state.importingFile) {
        item(key = "file_import_progress") {
          LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
      }

      item(key = "import_actions") {
        Column(modifier = Modifier.fillMaxWidth()) {
          ListItem(
            supportingContent = { Text(stringResource(StringsR.string.podcast_import_url_summary)) },
            leadingContent = {
              Icon(
                imageVector = VoiceIcons.Add,
                contentDescription = null,
              )
            },
            modifier = Modifier.clickable(onClick = viewModel::openImportUrlDialog),
          ) {
            Text(stringResource(StringsR.string.podcast_import_url))
          }
          ListItem(
            supportingContent = { Text(stringResource(StringsR.string.podcast_import_file_summary)) },
            leadingContent = {
              Icon(
                imageVector = VoiceIcons.Folder,
                contentDescription = null,
              )
            },
            modifier = Modifier.clickable(enabled = !state.importingFile) {
              openFileLauncher.launch(arrayOf("*/*"))
            },
          ) {
            Text(stringResource(StringsR.string.podcast_import_file))
          }
          HorizontalDivider(modifier = Modifier.padding(top = 4.dp))
        }
      }

      if (state.feeds.isEmpty()) {
        item(key = "empty_feeds") {
          Card(
            modifier = Modifier
              .fillMaxWidth()
              .padding(16.dp),
          ) {
            Column(
              modifier = Modifier.padding(16.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Text(
                text = stringResource(StringsR.string.podcast_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        item(key = "subscribed_header") {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            SectionHeader(
              title = stringResource(StringsR.string.podcast_discover_subscribed_group),
              modifier = Modifier.weight(1f),
            )
            TextButton(onClick = viewModel::toggleSelectionMode) {
              Text(
                stringResource(
                  if (state.selectionMode) {
                    StringsR.string.common_action_cancel
                  } else {
                    StringsR.string.podcast_batch_select
                  },
                ),
              )
            }
            IconButton(onClick = { viewModel.openFolderEditor(null) }) {
              Icon(
                imageVector = VoiceIcons.Add,
                contentDescription = stringResource(StringsR.string.podcast_folder_new),
              )
            }
          }
        }
        item(key = "folder_tabs") {
          PodcastFolderTabs(
            state = state,
            onSelectFolder = viewModel::selectFolder,
          )
        }
        if (state.selectionMode) {
          item(key = "batch_bar") {
            PodcastBatchBar(
              state = state,
              onSelectAll = { viewModel.selectAllVisibleFeeds(state.visibleFeeds.map { it.feedId }) },
              onMove = viewModel::requestMoveSelected,
              onDeleteFolder = { state.activeFolderId?.let(viewModel::requestDeleteActiveFolder) },
              onUnsubscribe = viewModel::requestUnsubscribeSelected,
            )
          }
        }
        if (state.visibleFeeds.isEmpty()) {
          item(key = "folder_empty") {
            Text(
              text = stringResource(
                if (state.activeFolderId == null) {
                  StringsR.string.podcast_empty
                } else {
                  StringsR.string.podcast_folder_empty
                },
              ),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(16.dp),
            )
          }
        }
        items(state.visibleFeeds, key = { it.feedId }) { feed ->
          SubscribedFeedRow(
            feed = feed,
            onShelf = feed.feedId in state.shelfFeedIds,
            refreshing = feed.feedId in state.refreshingFeedIds,
            selectionMode = state.selectionMode,
            selected = feed.feedId in state.selectedFeedIds,
            onToggleSelect = { viewModel.toggleFeedSelected(feed.feedId) },
            onToggleEnable = { enabled -> viewModel.toggleFeedEnabled(feed.feedId, enabled) },
            onRefresh = { viewModel.refreshFeed(feed.feedId) },
          )
        }
      }
    }
  }

  if (state.importUrlDialogOpen) {
    PodcastImportUrlSheet(
      url = state.importUrlInput,
      error = state.importUrlError,
      importing = state.importingUrl,
      folderName = state.folderOptions.firstOrNull { it.id == state.importFolderId }?.name
        ?: stringResource(StringsR.string.podcast_folder_uncategorised),
      pickingFolder = state.importFolderSheetOpen,
      folders = state.folderOptions,
      selectedFolderId = state.importFolderId,
      countFor = { folder -> state.feeds.inPodcastFolder(state.folders, folder.id).size },
      onUrlChange = viewModel::onImportUrlInputChange,
      onDismiss = viewModel::dismissImportUrlDialog,
      onOpenFolderPicker = viewModel::openImportFolderSheet,
      onDismissFolderPicker = viewModel::dismissImportFolderSheet,
      onPickFolder = viewModel::pickImportFolder,
      onConfirm = viewModel::confirmImportUrl,
    )
  }

  state.pendingBatchUnsubscribeCount?.let { count ->
    AlertDialog(
      onDismissRequest = viewModel::dismissBatchUnsubscribe,
      title = { Text(stringResource(StringsR.string.podcast_batch_unsubscribe)) },
      text = { Text(stringResource(StringsR.string.podcast_batch_unsubscribe_confirm, count)) },
      confirmButton = {
        TextButton(onClick = viewModel::confirmUnsubscribeSelected) {
          Text(
            text = stringResource(StringsR.string.podcast_batch_unsubscribe),
            color = MaterialTheme.colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(onClick = viewModel::dismissBatchUnsubscribe) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      },
    )
  }

  state.pendingUnsubscribeFeed?.let { target ->
    AlertDialog(
      onDismissRequest = viewModel::dismissUnsubscribe,
      title = { Text(stringResource(StringsR.string.podcast_unsubscribe)) },
      text = { Text(stringResource(StringsR.string.podcast_unsubscribe_confirm, target.title)) },
      confirmButton = {
        TextButton(onClick = viewModel::confirmUnsubscribe) {
          Text(
            text = stringResource(StringsR.string.podcast_unsubscribe),
            color = MaterialTheme.colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(onClick = viewModel::dismissUnsubscribe) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      },
    )
  }

  state.folderEditor?.let { editor ->
    AlertDialog(
      onDismissRequest = viewModel::dismissFolderEditor,
      title = {
        Text(
          stringResource(
            if (editor.folderId == null) {
              StringsR.string.podcast_folder_new
            } else {
              StringsR.string.podcast_folder_rename
            },
          ),
        )
      },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          OutlinedTextField(
            value = editor.name,
            onValueChange = viewModel::onFolderNameChange,
            singleLine = true,
            enabled = !editor.saving,
            label = { Text(stringResource(StringsR.string.podcast_folder_name_hint)) },
            isError = editor.error != null,
            modifier = Modifier.fillMaxWidth(),
          )
          editor.error?.let { message ->
            Text(
              text = message,
              color = MaterialTheme.colorScheme.error,
              style = MaterialTheme.typography.bodySmall,
            )
          }
        }
      },
      confirmButton = {
        TextButton(
          onClick = viewModel::confirmFolderEditor,
          enabled = editor.name.isNotBlank() && !editor.saving,
        ) {
          Text(stringResource(StringsR.string.common_dialog_confirm))
        }
      },
      dismissButton = {
        TextButton(
          onClick = viewModel::dismissFolderEditor,
          enabled = !editor.saving,
        ) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      },
    )
  }

  state.pendingDeleteFolder?.let { target ->
    AlertDialog(
      onDismissRequest = viewModel::dismissDeleteFolder,
      title = { Text(stringResource(StringsR.string.podcast_folder_delete_title)) },
      text = { Text(stringResource(StringsR.string.podcast_folder_delete_confirm, target.name)) },
      confirmButton = {
        TextButton(onClick = viewModel::confirmDeleteFolder) {
          Text(
            text = stringResource(StringsR.string.podcast_folder_delete_title),
            color = MaterialTheme.colorScheme.error,
          )
        }
      },
      dismissButton = {
        TextButton(onClick = viewModel::dismissDeleteFolder) {
          Text(stringResource(StringsR.string.common_action_cancel))
        }
      },
    )
  }

  state.folderPicker?.let { picker ->
    PodcastFolderSheet(
      title = stringResource(StringsR.string.podcast_folder_move),
      folders = state.folderOptions,
      selectedId = state.folders.feedFolders[picker.feedIds.firstOrNull()],
      countFor = { folder -> state.feeds.inPodcastFolder(state.folders, folder.id).size },
      onDismiss = viewModel::dismissFolderPicker,
      onPick = viewModel::confirmMoveFeed,
    )
  }
}

@Composable
private fun SectionHeader(
  title: String,
  modifier: Modifier = Modifier,
) {
  Text(
    text = title,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = modifier.padding(horizontal = 16.dp, vertical = 8.dp),
  )
}

/**
 * The batch action bar shown while selection mode is on.
 *
 * Laid out as one card so it reads as a single control instead of loose
 * buttons. There is no "remove from folder" action: the folder sheet already
 * offers "uncategorised" as a target, so a second button doing the same thing
 * only made the row crowded.
 */
@Composable
private fun PodcastBatchBar(
  state: PodcastSourcesViewState,
  onSelectAll: () -> Unit,
  onMove: () -> Unit,
  onDeleteFolder: () -> Unit,
  onUnsubscribe: () -> Unit,
) {
  val count = state.selectedFeedIds.size
  val hasSelection = count > 0
  val inFolder = state.activeFolderId != null
  val allSelected = state.visibleFeeds.isNotEmpty() &&
    state.selectedFeedIds.containsAll(state.visibleFeeds.map { it.feedId })
  val colors = MaterialTheme.colorScheme
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .padding(horizontal = 16.dp, vertical = 8.dp),
    shape = RoundedCornerShape(20.dp),
    color = colors.surfaceContainerLow,
  ) {
    Column(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(StringsR.string.podcast_batch_selected, count),
          modifier = Modifier.weight(1f),
          style = MaterialTheme.typography.titleSmall,
          color = colors.primary,
        )
        TextButton(onClick = onSelectAll) {
          Text(
            stringResource(
              if (allSelected) {
                StringsR.string.podcast_batch_clear_all
              } else {
                StringsR.string.podcast_batch_select_all
              },
            ),
          )
        }
      }
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        BatchAction(
          modifier = Modifier.weight(1f),
          label = stringResource(StringsR.string.podcast_batch_move),
          enabled = hasSelection,
          onClick = onMove,
        )
        if (inFolder) {
          BatchAction(
            modifier = Modifier.weight(1f),
            label = stringResource(StringsR.string.podcast_batch_delete_folder),
            enabled = hasSelection,
            onClick = onDeleteFolder,
          )
        }
        BatchAction(
          modifier = Modifier.weight(1f),
          label = stringResource(StringsR.string.podcast_batch_unsubscribe),
          enabled = hasSelection,
          onClick = onUnsubscribe,
        )
      }
    }
  }
}

/**
 * One batch action: an icon over a two-line label, so four actions fit on a
 * phone without the text being clipped the way a row of long button labels was.
 */
@Composable
private fun BatchAction(
  label: String,
  enabled: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val colors = MaterialTheme.colorScheme
  val contentColor = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.5f)
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(14.dp),
    color = if (enabled) colors.surfaceContainerHigh else colors.surfaceContainer,
  ) {
    Box(
      modifier = Modifier
        .fillMaxWidth()
        .clickable(enabled = enabled, onClick = onClick)
        .padding(vertical = 10.dp, horizontal = 4.dp),
      contentAlignment = Alignment.Center,
    ) {
      Text(
        text = label,
        style = MaterialTheme.typography.labelMedium,
        color = contentColor,
        textAlign = TextAlign.Center,
        maxLines = 2,
      )
    }
  }
}

/**
 * The selection marker: a ring that fills with the accent colour and a check.
 *
 * A round marker instead of a square checkbox because the rows already read as
 * a list of round covers; a square control fought that shape.
 */
@Composable
private fun PodcastSelectCircle(selected: Boolean) {
  val colors = MaterialTheme.colorScheme
  val fill by animateColorAsState(
    targetValue = if (selected) colors.primary else Color.Transparent,
    label = "podcast-select-fill",
  )
  val ring by animateColorAsState(
    targetValue = if (selected) colors.primary else colors.outline,
    label = "podcast-select-ring",
  )
  Box(
    modifier = Modifier
      .size(24.dp)
      .clip(CircleShape)
      .background(fill)
      .border(2.dp, ring, CircleShape),
    contentAlignment = Alignment.Center,
  ) {
    if (selected) {
      Icon(
        imageVector = VoiceIcons.Check,
        contentDescription = null,
        modifier = Modifier.size(15.dp),
        tint = colors.onPrimary,
      )
    }
  }
}

@Composable
private fun SubscribedFeedRow(
  feed: PodcastFeed,
  onShelf: Boolean,
  refreshing: Boolean,
  selectionMode: Boolean,
  selected: Boolean,
  onToggleSelect: () -> Unit,
  onToggleEnable: (Boolean) -> Unit,
  onRefresh: () -> Unit,
) {
  ListItem(
    modifier = if (selectionMode) {
      Modifier.clickable(onClick = onToggleSelect)
    } else {
      Modifier
    },
    leadingContent = {
      if (selectionMode) {
        PodcastSelectCircle(selected)
      } else {
        PodcastArtwork(
          coverUrl = feed.coverUrl,
          contentDescription = feed.title,
          sizeDp = 52,
        )
      }
    },
    supportingContent = {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (feed.author.isNotBlank()) {
          Text(
            text = feed.author,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
          )
        }
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (feed.episodeCount > 0) {
            Text(
              text = stringResource(StringsR.string.podcast_episode_count, feed.episodeCount),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          if (onShelf) {
            Surface(
              shape = RoundedCornerShape(4.dp),
              color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
              Text(
                text = stringResource(StringsR.string.podcast_on_shelf),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
              )
            }
          }
        }
      }
    },
    trailingContent = {
      // In selection mode the row is a checkbox target: per-feed actions would
      // make it ambiguous which one a tap hits.
      if (!selectionMode) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          if (PodcastIds.isSupportedHttpUrl(feed.feedUrl)) {
            IconButton(
              onClick = onRefresh,
              enabled = !refreshing,
            ) {
              if (refreshing) {
                CircularProgressIndicator(
                  modifier = Modifier.size(18.dp),
                  strokeWidth = 2.dp,
                )
              } else {
                Icon(
                  imageVector = VoiceIcons.Sync,
                  contentDescription = stringResource(StringsR.string.podcast_refresh),
                )
              }
            }
          }
          Switch(
            checked = feed.enabled,
            onCheckedChange = onToggleEnable,
          )
        }
      }
    },
  ) {
    Text(
      text = feed.title,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

/**
 * The folder row: "uncategorised" plus one chip per folder.
 *
 * A chip only selects. Renaming and deleting moved into batch mode, so the
 * folder row no longer carries a menu button per folder.
 */
@Composable
private fun PodcastFolderTabs(
  state: PodcastSourcesViewState,
  onSelectFolder: (String?) -> Unit,
) {
  Row(
    modifier = Modifier
      .fillMaxWidth()
      .horizontalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    FilterChip(
      selected = state.activeFolderId == null,
      onClick = { onSelectFolder(null) },
      label = { Text(stringResource(StringsR.string.podcast_folder_uncategorised)) },
    )
    state.folderOptions.forEach { folder ->
      FilterChip(
        selected = state.activeFolderId == folder.id,
        onClick = { onSelectFolder(folder.id) },
        label = { Text(folder.name) },
      )
    }
  }
}

@Composable
internal fun PodcastArtwork(
  coverUrl: String,
  contentDescription: String?,
  sizeDp: Int,
  modifier: Modifier = Modifier,
) {
  val shape = RoundedCornerShape(10.dp)
  if (coverUrl.isNotBlank()) {
    AsyncImage(
      model = coverUrl,
      contentDescription = contentDescription,
      contentScale = ContentScale.Crop,
      modifier = modifier
        .size(sizeDp.dp)
        .clip(shape)
        .background(MaterialTheme.colorScheme.surfaceVariant),
    )
  } else {
    Box(
      modifier = modifier
        .size(sizeDp.dp)
        .clip(shape)
        .background(MaterialTheme.colorScheme.surfaceVariant),
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = VoiceIcons.RssFeed,
        contentDescription = contentDescription,
        tint = MaterialTheme.colorScheme.primary,
      )
    }
  }
}

private fun formatDurationSeconds(totalSeconds: Int): String {
  val safe = totalSeconds.coerceAtLeast(0)
  val hours = safe / 3600
  val minutes = (safe % 3600) / 60
  val seconds = safe % 60
  return if (hours > 0) {
    "%d:%02d:%02d".format(hours, minutes, seconds)
  } else {
    "%02d:%02d".format(minutes, seconds)
  }
}
