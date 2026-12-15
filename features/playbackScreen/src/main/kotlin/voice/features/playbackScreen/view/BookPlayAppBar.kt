package voice.features.playbackScreen.view

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import voice.core.strings.R
import voice.core.playback.PlaybackMode
import voice.core.ui.icons.VoiceIcons
import voice.features.playbackScreen.BookPlayViewState

@Composable
internal fun BookPlayAppBar(
  viewState: BookPlayViewState,
  onSleepTimerClick: () -> Unit,
  onBookmarkClick: () -> Unit,
  onBookmarkLongClick: () -> Unit,
  onSpeedChangeClick: () -> Unit,
  onPlaybackModeClick: () -> Unit,
  onSkipSilenceClick: () -> Unit,
  onVolumeBoostClick: () -> Unit,
  onSkipIntroOutroClick: () -> Unit,
  onCloseClick: () -> Unit,
  useLandscapeLayout: Boolean,
  onSaveAction: ((Boolean) -> Unit)? = null,
) {
  val compact = onSaveAction != null && with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() < 344.dp }
  val actionModifier = if (compact) Modifier.width(40.dp) else Modifier
  val appBarActions: @Composable RowScope.() -> Unit = {
    if (onSaveAction != null) {
      Box(
        modifier = Modifier
          .size(if (compact) 40.dp else 48.dp)
          .combinedClickable(
            role = Role.Button,
            onClick = { onSaveAction(false) },
            onLongClick = { onSaveAction(true) },
            onLongClickLabel = stringResource(R.string.playback_change_save_folder),
            indication = ripple(bounded = false, radius = 20.dp),
            interactionSource = remember { MutableInteractionSource() },
          ),
        contentAlignment = Alignment.Center,
      ) {
        Icon(imageVector = VoiceIcons.FolderPlus, contentDescription = stringResource(R.string.playback_save_to_folder))
      }
    }
    Box(
      modifier = Modifier.size(40.dp).combinedClickable(
        onClick = onBookmarkClick,
        onLongClick = onBookmarkLongClick,
        indication = ripple(bounded = false, radius = 20.dp),
        interactionSource = remember { MutableInteractionSource() },
      ),
      contentAlignment = Alignment.Center,
    ) {
      Icon(VoiceIcons.CollectionsBookmark, contentDescription = stringResource(R.string.bookmark_title))
    }
    IconButton(onClick = onSleepTimerClick, modifier = actionModifier) {
      val sleepTimerIcon = if (viewState.sleepTimerState is BookPlayViewState.SleepTimerViewState.Disabled) {
        VoiceIcons.Bedtime
      } else {
        VoiceIcons.BedtimeOff
      }
      Icon(
        imageVector = sleepTimerIcon,
        contentDescription = stringResource(id = R.string.sleep_timer_action_open),
      )
    }
    IconButton(onClick = onPlaybackModeClick, modifier = actionModifier) {
      val (icon, description) = when (viewState.playbackMode) {
        PlaybackMode.Sequential -> VoiceIcons.PlaybackSequential to R.string.playback_mode_sequential
        PlaybackMode.Shuffle -> VoiceIcons.PlaybackShuffle to R.string.playback_mode_shuffle
        PlaybackMode.RepeatAll -> VoiceIcons.PlaybackRepeatAll to R.string.playback_mode_repeat_all
      }
      Icon(imageVector = icon, contentDescription = stringResource(description))
    }
    IconButton(onClick = onSpeedChangeClick, modifier = actionModifier) {
      Icon(
        imageVector = VoiceIcons.Speed,
        contentDescription = stringResource(id = R.string.playback_speed_title),
      )
    }
    OverflowMenu(
      skipSilence = viewState.skipSilence,
      onSkipSilenceClick = onSkipSilenceClick,
      onVolumeBoostClick = onVolumeBoostClick,
      onSkipIntroOutroClick = onSkipIntroOutroClick,
    )
  }
  if (useLandscapeLayout) {
    TopAppBar(
      navigationIcon = {
        CloseIcon(onCloseClick)
      },
      actions = appBarActions,
      title = {
        AppBarTitle(viewState.title)
      },
    )
  } else {
    LargeTopAppBar(
      navigationIcon = {
        CloseIcon(onCloseClick)
      },
      actions = appBarActions,
      title = {
        AppBarTitle(viewState.title)
      },
    )
  }
}
