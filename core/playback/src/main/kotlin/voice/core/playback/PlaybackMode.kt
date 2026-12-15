package voice.core.playback

import androidx.media3.common.Player

enum class PlaybackMode {
  Sequential,
  Shuffle,
  RepeatAll,
  ;

  fun next(): PlaybackMode = when (this) {
    Sequential -> Shuffle
    Shuffle -> RepeatAll
    RepeatAll -> Sequential
  }
}

internal fun Player.playbackMode(): PlaybackMode = when {
  shuffleModeEnabled -> PlaybackMode.Shuffle
  repeatMode == Player.REPEAT_MODE_ALL -> PlaybackMode.RepeatAll
  else -> PlaybackMode.Sequential
}

internal fun Player.applyPlaybackMode(mode: PlaybackMode) {
  repeatMode = if (mode == PlaybackMode.RepeatAll) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
  shuffleModeEnabled = mode == PlaybackMode.Shuffle
}

internal fun Int.toPlaybackMode(): PlaybackMode = PlaybackMode.entries.getOrElse(this) { PlaybackMode.Sequential }
