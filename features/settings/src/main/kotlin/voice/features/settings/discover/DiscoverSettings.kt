package voice.features.settings.discover

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import voice.core.common.rootGraphAs
import voice.core.online.OnlineRecommendGroup
import voice.core.online.OnlineSourceInfo
import voice.core.online.OnlineSourceService
import voice.core.ui.DragHandle
import voice.core.ui.VerticalDragReorderState
import voice.core.ui.icons.VoiceIcons
import voice.features.settings.views.DiscoverPageRow
import voice.navigation.Destination
import voice.navigation.NavEntryProvider
import voice.core.strings.R as StringsR

@Composable
private fun DiscoverSettingsScreen(
  viewState: DiscoverSettingsViewState,
  onBack: () -> Unit,
  onToggleDiscoverPage: () -> Unit,
  onReorderSources: (List<String>) -> Unit,
  onReorderGroups: (String, List<String>) -> Unit,
) {
  val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
  val listState = rememberLazyListState()
  val drag = remember { VerticalDragReorderState() }
  // Hold the local order while dragging so DataStore emissions never snap rows back mid-gesture.
  var sourceOrder by remember { mutableStateOf<List<String>>(emptyList()) }
  var expandedSource by remember { mutableStateOf<String?>(null) }

  val currentSourceIds = viewState.sources.map { it.name }
  val sourceIdSet = currentSourceIds.toSet()
  LaunchedEffect(sourceIdSet) {
    sourceOrder = currentSourceIds
  }

  val byId = viewState.sources.associateBy { it.name }
  val orderedSources = remember(viewState.sources, sourceOrder) {
    sourceOrder.mapNotNull { byId[it] } + viewState.sources.filter { it.name !in sourceOrder }
  }

  fun startDrag(key: String) {
    drag.start(key)
  }

  fun dragBy(deltaY: Float) {
    val crossing = drag.dragBy(deltaY, listState) ?: return
    val key = crossing.draggedKey
    val targetKey = crossing.targetKey
    val from = sourceOrder.indexOf(key.removePrefix(SOURCE_KEY_PREFIX))
    val to = sourceOrder.indexOf(targetKey.removePrefix(SOURCE_KEY_PREFIX))
    if (from < 0 || to < 0 || from == to) return
    sourceOrder = sourceOrder.toMutableList().also { it.add(to, it.removeAt(from)) }
    // Persist on each crossing so releasing outside the handle never drops the new order.
    onReorderSources(sourceOrder)
    drag.afterSwap(crossing)
  }

  fun finishDrag() {
    if (drag.finish() == null) return
    if (sourceOrder.isNotEmpty()) {
      onReorderSources(sourceOrder)
    }
  }

  Scaffold(
    modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
    topBar = {
      TopAppBar(
        scrollBehavior = scrollBehavior,
        title = { Text(stringResource(StringsR.string.settings_discover_title)) },
        navigationIcon = {
          IconButton(onClick = onBack) {
            Icon(
              imageVector = VoiceIcons.ArrowBack,
              contentDescription = stringResource(StringsR.string.common_action_close),
            )
          }
        },
      )
    },
  ) { contentPadding ->
    LazyColumn(
      state = listState,
      contentPadding = contentPadding,
    ) {
      item(key = "discover_page_toggle") {
        DiscoverPageRow(
          enabled = viewState.discoverPageEnabled,
          onToggle = onToggleDiscoverPage,
        )
      }
      item(key = "discover_order_divider") {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
      }
      item(key = "discover_order_header") {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text(
            text = stringResource(StringsR.string.settings_discover_source_order_title),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = stringResource(StringsR.string.settings_discover_source_order_summary),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      if (viewState.sourcesLoaded && orderedSources.isEmpty()) {
        item(key = "discover_order_empty") {
          Text(
            text = stringResource(StringsR.string.settings_discover_source_order_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp),
          )
        }
      } else {
        itemsIndexed(
          items = orderedSources,
          key = { _, source -> "$SOURCE_KEY_PREFIX${source.name}" },
        ) { index, source ->
          val rowKey = "$SOURCE_KEY_PREFIX${source.name}"
          val dragging = drag.draggingKey == rowKey
          val baseModifier = if (dragging) {
            Modifier.animateItem(placementSpec = null)
          } else {
            Modifier.animateItem()
          }
          DiscoverOrderSourceRow(
            index = index,
            source = source,
            groups = viewState.sourceGroups.filter { it.source == source.name },
            groupOrder = viewState.groupOrder[source.name].orEmpty(),
            canReorderGroups = source.name in viewState.groupOrderingSources,
            expanded = expandedSource == source.name,
            onToggleExpand = { expandedSource = if (expandedSource == source.name) null else source.name },
            onReorderGroups = { order -> onReorderGroups(source.name, order) },
            modifier = baseModifier
              .zIndex(if (dragging) 1f else 0f)
              .graphicsLayer { translationY = if (dragging) drag.dragOffset else 0f },
            onDragStart = { startDrag(rowKey) },
            onDrag = ::dragBy,
            onDragEnd = ::finishDrag,
          )
        }
      }
    }
  }
}

@Composable
private fun DiscoverOrderSourceRow(
  index: Int,
  source: OnlineSourceInfo,
  groups: List<OnlineRecommendGroup>,
  groupOrder: List<String>,
  canReorderGroups: Boolean,
  expanded: Boolean,
  onToggleExpand: () -> Unit,
  onReorderGroups: (List<String>) -> Unit,
  onDragStart: () -> Unit,
  onDrag: (Float) -> Unit,
  onDragEnd: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(modifier = modifier) {
    ListItem(
      leadingContent = {
        Text(
          text = "${index + 1}",
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      },
      supportingContent = {
        if (source.displayName.isNotBlank() && source.displayName != source.name) {
          Text(source.name)
        }
      },
      trailingContent = {
        Row(verticalAlignment = Alignment.CenterVertically) {
          if (groups.size > 1 && canReorderGroups) {
            IconButton(onClick = onToggleExpand) {
              Icon(
                imageVector = if (expanded) VoiceIcons.ExpandLess else VoiceIcons.ExpandMore,
                contentDescription = null,
              )
            }
          }
          DragHandle(
            onDragStart = onDragStart,
            onDrag = onDrag,
            onDragEnd = onDragEnd,
          )
        }
      },
    ) {
      Text(source.displayName.ifBlank { source.name })
    }
    if (expanded && groups.isNotEmpty()) {
      val sortedGroups = remember(groups, groupOrder) {
        OnlineSourceService.sortBySourceOrder(groups, groupOrder) { it.groupId }
      }
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .padding(start = 32.dp, end = 24.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        sortedGroups.forEachIndexed { groupIndex, group ->
          ListItem(
            modifier = Modifier.clip(MaterialTheme.shapes.medium),
            leadingContent = {
              Text(
                text = "${groupIndex + 1}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            },
            trailingContent = {
              Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                  onClick = {
                    val ids = sortedGroups.map { it.groupId }.toMutableList()
                    if (groupIndex > 0) {
                      ids.add(groupIndex - 1, ids.removeAt(groupIndex))
                      onReorderGroups(ids)
                    }
                  },
                  enabled = groupIndex > 0,
                ) { Text("↑") }
                TextButton(
                  onClick = {
                    val ids = sortedGroups.map { it.groupId }.toMutableList()
                    if (groupIndex < ids.lastIndex) {
                      ids.add(groupIndex + 1, ids.removeAt(groupIndex))
                      onReorderGroups(ids)
                    }
                  },
                  enabled = groupIndex < sortedGroups.lastIndex,
                ) { Text("↓") }
              }
            },
          ) {
            Text(group.name)
          }
        }
      }
    }
  }
}

private const val SOURCE_KEY_PREFIX = "src:"

@ContributesTo(AppScope::class)
interface DiscoverSettingsGraph {
  val discoverSettingsViewModel: DiscoverSettingsViewModel
}

@ContributesTo(AppScope::class)
interface DiscoverSettingsProvider {

  @Provides
  @IntoSet
  fun discoverSettingsNavEntryProvider(): NavEntryProvider<*> = NavEntryProvider<Destination.DiscoverSettings> { key ->
    NavEntry(key) {
      DiscoverSettings()
    }
  }
}

@Composable
fun DiscoverSettings() {
  val viewModel = retain<DiscoverSettingsViewModel> { rootGraphAs<DiscoverSettingsGraph>().discoverSettingsViewModel }
  val viewState = viewModel.viewState()
  DiscoverSettingsScreen(
    viewState = viewState,
    onBack = viewModel::back,
    onToggleDiscoverPage = viewModel::toggleDiscoverPage,
    onReorderSources = viewModel::reorderSources,
    onReorderGroups = viewModel::reorderGroups,
  )
}
