package voice.features.playbackScreen

import androidx.compose.runtime.Immutable
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.online.OnlinePlaybackErrorKind
import voice.core.online.OnlineSubtitleCue
import voice.core.playback.PlaybackMode
import voice.core.playback.misc.Decibel
import voice.features.sleepTimer.SleepTimerViewState
import kotlin.time.Duration

@Immutable
data class BookPlayViewState(
  val chapterName: String?,
  val showPreviousNextButtons: Boolean,
  val title: String,
  val sleepTimerState: SleepTimerViewState,
  val playedTime: Duration,
  val duration: Duration,
  val playing: Boolean,
  val cover: String?,
  val skipSilence: Boolean,
  val trackArtwork: ByteArray? = null,
  val trackArtworkLoading: Boolean = false,
  /** 在线章节自带的封面地址（如电台曲目的专辑图），null 时回退书封面。 */
  val chapterCoverUrl: String? = null,
  val loading: Boolean = false,
  val playbackMode: PlaybackMode = PlaybackMode.Sequential,
  /**
   * 直播源（HLS 滑动窗口）：进度条没有意义，显示「直播中」并禁用快进快退。
   * 默认 false，点播书籍的行为完全不变。
   */
  val isLive: Boolean = false,
  val seekTarget: PlaybackSeekTarget? = null,
  /**
   * 音源是否支持字幕。true 时播放页启用左滑字幕入口；false 时入口完全
   * 隐藏，播放页体验与从前完全一致。
   */
  val subtitlesAvailable: Boolean = false,
  /** 当前章节的字幕。空列表配合 [subtitlesAvailable] 表示本集暂无字幕。 */
  val subtitles: List<OnlineSubtitleCue> = emptyList(),
  val subtitlesLoading: Boolean = false,
  /** 当前章节内的播放位置（毫秒），字幕面板用它做进度同步高亮。 */
  val chapterPositionMs: Long = 0L,
) {

  sealed interface SleepTimerViewState {
    data object Disabled : SleepTimerViewState

    sealed interface Enabled : SleepTimerViewState {
      data object WithEndOfChapter : Enabled

      @JvmInline
      value class WithDuration(val leftDuration: Duration) : Enabled
    }
  }

  init {
    require(duration > Duration.ZERO) {
      "Duration must be positive in $this"
    }
  }
}

@Immutable
data class PlaybackSeekTarget(
  val bookId: BookId,
  val chapterId: ChapterId,
  val markStartMs: Long,
)

internal sealed interface BookPlayDialogViewState {
  data class SpeedDialog(val speed: Float) : BookPlayDialogViewState {

    val maxSpeed: Float get() = if (speed < 2F) 2F else 3.5F
  }

  data class VolumeGainDialog(
    val gain: Decibel,
    val valueFormatted: String,
    val maxGain: Decibel,
  ) : BookPlayDialogViewState

  data class SkipDialog(
    val skipIntroSeconds: Long,
    val skipOutroSeconds: Long,
  ) : BookPlayDialogViewState

  data class SelectChapterDialog(
    val items: List<ItemViewState>,
    val ranges: List<RangeViewState> = emptyList(),
  ) : BookPlayDialogViewState {

    data class ItemViewState(
      val target: PlaybackSeekTarget,
      val number: Int,
      val name: String,
      val active: Boolean,
      val time: String,
    )

    data class RangeViewState(
      val firstNumber: Int,
      val lastNumber: Int,
      val startIndex: Int,
      val containsCurrent: Boolean,
    )
  }

  @JvmInline
  value class SleepTimer(val viewState: SleepTimerViewState) : BookPlayDialogViewState
}

/**
 * 取流失败要弹给用户看的原文。
 *
 * 不同源的报错格式完全不一样（有的给 HTTP 状态码，有的给业务 msg，有的只说
 * 拿不到地址），所以 [detail] 一律照搬源脚本抛出的字符串，App 不替它们组织
 * 语言 —— 拼接、归类、改写成"这一章没有音频"都只会把真正的原因盖掉。
 * [kind] 只在源什么都没说（[detail] 为空）时用来选一句兜底文案。
 */
@Immutable
internal data class BookPlaySourceErrorViewState(
  val kind: OnlinePlaybackErrorKind,
  val detail: String? = null,
)
