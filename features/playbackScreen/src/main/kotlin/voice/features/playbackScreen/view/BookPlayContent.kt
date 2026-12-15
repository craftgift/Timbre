package voice.features.playbackScreen.view

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import voice.core.data.BookId
import voice.core.ui.trackArtworkCoverKey
import voice.features.playbackScreen.BookPlayViewState
import kotlin.time.Duration

@Composable
internal fun BookPlayContent(
  contentPadding: PaddingValues,
  viewState: BookPlayViewState,
  bookId: BookId,
  onPlayClick: () -> Unit,
  onRewindClick: () -> Unit,
  onFastForwardClick: () -> Unit,
  onSeek: (Duration) -> Unit,
  onSkipToNext: () -> Unit,
  onSkipToPrevious: () -> Unit,
  onCurrentChapterClick: () -> Unit,
  useLandscapeLayout: Boolean,
) {
  val seekTarget = viewState.seekTarget
  val artworkKey = androidx.compose.runtime.remember(bookId, seekTarget?.chapterId) {
    fun String.remote() = startsWith("https://", true) || startsWith("http://", true)
    seekTarget?.chapterId?.takeIf { bookId.value.remote() && it.value.remote() }?.let { trackArtworkCoverKey(bookId, it) }
  }
  val currentSeekTarget = rememberUpdatedState(seekTarget)
  val seek = { position: Duration ->
    if (currentSeekTarget.value == seekTarget) onSeek(position)
  }
  if (useLandscapeLayout) {
    Row(
      Modifier.padding(contentPadding),
    ) {
      CoverRow(
        bookId = bookId,
        artworkKey = artworkKey,
        cover = viewState.trackArtwork ?: viewState.chapterCoverUrl ?: viewState.cover,
        fallbackCover = viewState.cover,
        loading = viewState.trackArtworkLoading,
        onPlayClick = onPlayClick,
        sleepTimerState = viewState.sleepTimerState,
        modifier = Modifier
          .fillMaxHeight()
          .weight(1F)
          .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
      )
      Column(
        modifier = Modifier
          .fillMaxHeight()
          .weight(1F),
        verticalArrangement = Arrangement.Center,
      ) {
        viewState.chapterName?.let { chapterName ->
          ChapterRow(
            chapterName = chapterName,
            nextPreviousVisible = viewState.showPreviousNextButtons,
            onSkipToNext = onSkipToNext,
            onSkipToPrevious = onSkipToPrevious,
            onCurrentChapterClick = onCurrentChapterClick,
          )
        }
        Spacer(modifier = Modifier.size(20.dp))
        if (viewState.isLive) {
          LiveRow()
        } else {
          key(seekTarget) {
            SliderRow(
              duration = viewState.duration,
              playedTime = viewState.playedTime,
              onSeek = seek,
            )
          }
        }
        Spacer(modifier = Modifier.size(16.dp))
        PlaybackRow(
          playing = viewState.playing,
          onPlayClick = onPlayClick,
          onRewindClick = onRewindClick,
          onFastForwardClick = onFastForwardClick,
          loading = viewState.loading,
          live = viewState.isLive,
        )
      }
    }
  } else {
    Column(
      Modifier.padding(contentPadding),
    ) {
      CoverRow(
        bookId = bookId,
        artworkKey = artworkKey,
        onPlayClick = onPlayClick,
        cover = viewState.trackArtwork ?: viewState.chapterCoverUrl ?: viewState.cover,
        fallbackCover = viewState.cover,
        loading = viewState.trackArtworkLoading,
        sleepTimerState = viewState.sleepTimerState,
        modifier = Modifier
          .fillMaxWidth()
          .weight(1F)
          .padding(start = 16.dp, end = 16.dp, top = 8.dp),
      )
      viewState.chapterName?.let { chapterName ->
        Spacer(modifier = Modifier.size(16.dp))
        ChapterRow(
          chapterName = chapterName,
          nextPreviousVisible = viewState.showPreviousNextButtons,
          onSkipToNext = onSkipToNext,
          onSkipToPrevious = onSkipToPrevious,
          onCurrentChapterClick = onCurrentChapterClick,
        )
      }
      Spacer(modifier = Modifier.size(20.dp))
      if (viewState.isLive) {
        LiveRow()
      } else {
        key(seekTarget) {
          SliderRow(
            duration = viewState.duration,
            playedTime = viewState.playedTime,
            onSeek = seek,
          )
        }
      }
      Spacer(modifier = Modifier.size(16.dp))
      PlaybackRow(
        playing = viewState.playing,
        onPlayClick = onPlayClick,
        onRewindClick = onRewindClick,
        onFastForwardClick = onFastForwardClick,
        loading = viewState.loading,
        live = viewState.isLive,
      )
      Spacer(modifier = Modifier.size(40.dp))
    }
  }
}
