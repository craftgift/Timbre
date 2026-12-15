package voice.features.playbackScreen.view

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import voice.core.data.BookId
import voice.core.ui.VoiceTheme
import voice.core.ui.icons.VoiceIcons
import voice.features.playbackScreen.BookPlayViewState
import voice.features.playbackScreen.SaveNotice
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@Composable
private fun SaveNoticeBubble(notice: SaveNotice) {
  val colors = MaterialTheme.colorScheme
  Surface(
    modifier = Modifier.fillMaxHeight().statusBarsPadding().wrapContentHeight(Alignment.CenterVertically)
      .padding(horizontal = 20.dp).widthIn(max = 340.dp),
    shape = if (notice.success) CircleShape else RoundedCornerShape(22.dp),
    color = colors.surfaceContainerHigh,
    contentColor = colors.onSurface,
    shadowElevation = 4.dp,
  ) {
    Row(
      modifier = Modifier.padding(start = if (notice.success) 12.dp else 18.dp, end = 18.dp, top = 11.dp, bottom = 11.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (notice.success) {
        Icon(
          VoiceIcons.Check,
          contentDescription = null,
          modifier = Modifier.padding(end = 9.dp).size(22.dp).background(colors.primary, CircleShape).padding(3.dp),
          tint = colors.onPrimary,
        )
      }
      Text(
        text = notice.message,
        style = MaterialTheme.typography.titleSmall,
        maxLines = if (notice.success) 1 else Int.MAX_VALUE,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
internal fun BookPlayView(
  viewState: BookPlayViewState,
  bookId: BookId,
  useLandscapeLayout: Boolean,
  onPlayClick: () -> Unit,
  onRewindClick: () -> Unit,
  onFastForwardClick: () -> Unit,
  onSeek: (Duration) -> Unit,
  onSleepTimerClick: () -> Unit,
  onBookmarkClick: () -> Unit,
  onBookmarkLongClick: () -> Unit,
  onSpeedChangeClick: () -> Unit,
  onPlaybackModeClick: () -> Unit,
  onSkipSilenceClick: () -> Unit,
  onVolumeBoostClick: () -> Unit,
  onSkipIntroOutroClick: () -> Unit,
  onSkipToNext: () -> Unit,
  onSkipToPrevious: () -> Unit,
  onCloseClick: () -> Unit,
  onCurrentChapterClick: () -> Unit,
  snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
  onSaveAction: ((Boolean) -> Unit)? = null,
) {
  val scope = rememberCoroutineScope()
  val hasSubtitles = viewState.subtitlesAvailable
  key(bookId) {
    val pageCount = if (hasSubtitles) 2 else 1
    val pagerState = rememberPagerState(pageCount = { pageCount })
    // 字幕能力消失（如换源后不支持）时不能停在已不存在的字幕页上。
    LaunchedEffect(pageCount) {
      if (pagerState.currentPage >= pageCount) {
        pagerState.scrollToPage(pageCount - 1)
      }
    }
    Box(
      Modifier
        .fillMaxSize()
        .background(MaterialTheme.colorScheme.surface),
    ) {
      HorizontalPager(
        state = pagerState,
        modifier = Modifier.fillMaxSize(),
        // 两页始终保持组合，切回播放页不重建、不露空白底色。
        beyondViewportPageCount = 1,
      ) { page ->
        if (page == 0) {
          Scaffold(
            snackbarHost = {
              SnackbarHost(hostState = snackbarHostState) { data ->
                val notice = data.visuals as? SaveNotice
                if (notice == null) Snackbar(data) else SaveNoticeBubble(notice)
              }
            },
            topBar = {
              BookPlayAppBar(
                viewState = viewState,
                onSleepTimerClick = onSleepTimerClick,
                onBookmarkClick = onBookmarkClick,
                onBookmarkLongClick = onBookmarkLongClick,
                onSpeedChangeClick = onSpeedChangeClick,
                onPlaybackModeClick = onPlaybackModeClick,
                onSaveAction = onSaveAction,
                onSkipSilenceClick = onSkipSilenceClick,
                onVolumeBoostClick = onVolumeBoostClick,
                onSkipIntroOutroClick = onSkipIntroOutroClick,
                onCloseClick = onCloseClick,
                useLandscapeLayout = useLandscapeLayout,
              )
            },
            content = {
              BookPlayContent(
                contentPadding = it,
                viewState = viewState,
                bookId = bookId,
                onPlayClick = onPlayClick,
                onRewindClick = onRewindClick,
                onFastForwardClick = onFastForwardClick,
                onSeek = onSeek,
                onSkipToNext = onSkipToNext,
                onSkipToPrevious = onSkipToPrevious,
                onCurrentChapterClick = onCurrentChapterClick,
                useLandscapeLayout = useLandscapeLayout,
              )
            },
          )
        } else {
          SubtitlePanel(
            viewState = viewState,
            onSeekToChapterPosition = { ms -> onSeek(ms.milliseconds) },
          )
        }
      }
      if (hasSubtitles) {
        SubtitlePageIndicator(
          activeSubtitlePage = pagerState.currentPage == 1,
          onClick = {
            scope.launch {
              pagerState.animateScrollToPage(if (pagerState.currentPage == 1) 0 else 1)
            }
          },
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .navigationBarsPadding()
            .padding(bottom = 16.dp),
        )
      }
    }
  }
}

@Composable
@Preview
private fun BookPlayPreview(
  @PreviewParameter(BookPlayViewStatePreviewProvider::class)
  viewState: BookPlayViewState,
) {
  VoiceTheme {
    BookPlayView(
      viewState = viewState,
      bookId = BookId("preview"),
      onPlayClick = {},
      onRewindClick = {},
      onFastForwardClick = {},
      onSeek = {},
      onSleepTimerClick = {},
      onBookmarkClick = {},
      onBookmarkLongClick = {},
      onSpeedChangeClick = {},
      onPlaybackModeClick = {},
      onSkipSilenceClick = {},
      onVolumeBoostClick = {},
      onSkipIntroOutroClick = {},
      onSkipToNext = {},
      onSkipToPrevious = {},
      onCloseClick = {},
      onCurrentChapterClick = {},
      useLandscapeLayout = false,
    )
  }
}

private class BookPlayViewStatePreviewProvider : PreviewParameterProvider<BookPlayViewState> {
  override val values = sequence {
    val initial = BookPlayViewState(
      chapterName = "My Chapter",
      showPreviousNextButtons = false,
      cover = null,
      duration = 10.minutes,
      playedTime = 3.minutes,
      playing = true,
      skipSilence = true,
      sleepTimerState = BookPlayViewState.SleepTimerViewState.Disabled,
      title = "Das Ende der Welt",
    )
    yield(initial)
    yield(
      initial.copy(
        showPreviousNextButtons = !initial.showPreviousNextButtons,
        playing = !initial.playing,
        skipSilence = !initial.skipSilence,
      ),
    )
    yield(initial.copy(chapterName = null))
  }
}
