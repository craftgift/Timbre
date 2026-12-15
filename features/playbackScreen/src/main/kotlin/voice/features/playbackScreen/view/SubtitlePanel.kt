package voice.features.playbackScreen.view

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import voice.core.online.OnlineSubtitleCue
import voice.core.strings.R as StringsR
import voice.features.playbackScreen.BookPlayViewState

/**
 * 全屏字幕面板，播放页左滑打开。当前句与播放进度同步高亮并自动滚动，
 * 点击任意一句跳到那句开始播放；右滑跟手滑出回到播放页。
 */
@Composable
internal fun SubtitlePanel(
  viewState: BookPlayViewState,
  onSeekToChapterPosition: (Long) -> Unit,
  modifier: Modifier = Modifier,
) {
  Box(
    modifier = modifier
      .fillMaxSize()
      .background(MaterialTheme.colorScheme.surface)
      .statusBarsPadding()
      .navigationBarsPadding(),
  ) {
    val subtitles = viewState.subtitles
    when {
      viewState.subtitlesLoading -> {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          CircularProgressIndicator()
        }
      }
      subtitles.isEmpty() -> {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
          Text(
            text = stringResource(StringsR.string.playback_subtitle_empty),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      else -> {
        SubtitleCueList(
          cues = subtitles,
          positionMs = viewState.chapterPositionMs,
          onSeekToChapterPosition = onSeekToChapterPosition,
          modifier = Modifier.padding(bottom = 48.dp),
        )
      }
    }
  }
}

@Composable
private fun SubtitleCueList(
  cues: List<OnlineSubtitleCue>,
  positionMs: Long,
  onSeekToChapterPosition: (Long) -> Unit,
  modifier: Modifier = Modifier,
) {
  val listState = rememberLazyListState()
  val activeIndex = cues.indexOfFirst { positionMs >= it.startMs && positionMs < it.endMs }
  LaunchedEffect(activeIndex) {
    if (activeIndex >= 0) {
      listState.animateScrollToItem((activeIndex - 3).coerceAtLeast(0))
    }
  }
  LazyColumn(
    state = listState,
    modifier = modifier.fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
  ) {
    itemsIndexed(cues) { index, cue ->
      val active = index == activeIndex
      Text(
        text = cue.text,
        style = MaterialTheme.typography.bodyLarge,
        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
        color = if (active) {
          MaterialTheme.colorScheme.primary
        } else {
          MaterialTheme.colorScheme.onSurfaceVariant
        },
        modifier = Modifier
          .fillMaxWidth()
          .clickable { onSeekToChapterPosition(cue.startMs) }
          .padding(vertical = 12.dp),
      )
    }
  }
}

/** 播放/暂停键下方的双长条页面指示器：播放器一页、字幕一页。 */
@Composable
internal fun SubtitlePageIndicator(
  activeSubtitlePage: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Row(
    modifier = modifier
      .clickable(
        onClickLabel = stringResource(StringsR.string.playback_subtitle_island_hint),
        onClick = onClick,
      )
      .padding(horizontal = 8.dp, vertical = 8.dp),
    horizontalArrangement = Arrangement.spacedBy(6.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(
      modifier = Modifier
        .width(if (activeSubtitlePage) 8.dp else 20.dp)
        .height(4.dp)
        .background(
          color = if (activeSubtitlePage) {
            MaterialTheme.colorScheme.onSurfaceVariant
          } else {
            MaterialTheme.colorScheme.primary
          },
          shape = RoundedCornerShape(2.dp),
        ),
    )
    Box(
      modifier = Modifier
        .width(if (activeSubtitlePage) 20.dp else 8.dp)
        .height(4.dp)
        .background(
          color = if (activeSubtitlePage) {
            MaterialTheme.colorScheme.primary
          } else {
            MaterialTheme.colorScheme.onSurfaceVariant
          },
          shape = RoundedCornerShape(2.dp),
        ),
    )
  }
}
