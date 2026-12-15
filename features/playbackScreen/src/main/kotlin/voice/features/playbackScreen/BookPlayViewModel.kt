package voice.features.playbackScreen

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import voice.core.common.DispatcherProvider
import voice.core.common.MainScope
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.KioskModeDemoData
import voice.core.data.PlaybackPosition
import voice.core.data.TrackSidecarReader
import voice.core.data.durationMs
import voice.core.data.markForPosition
import voice.core.data.repo.BookRepository
import voice.core.data.repo.BookmarkRepo
import voice.core.data.sleeptimer.SleepTimerPreference
import voice.core.data.store.CurrentBookStore
import voice.core.data.store.SleepTimerPreferenceStore
import voice.core.featureflag.ExperimentalPlaybackPersistenceQualifier
import voice.core.featureflag.FeatureFlag
import voice.core.featureflag.KioskModeFeatureFlagQualifier
import voice.core.logging.api.Logger
import voice.core.online.OnlinePlaybackCatalog
import voice.core.online.OnlineSubtitleCue
import voice.core.playback.CurrentBookResolver
import voice.core.playback.PlayerController
import voice.core.playback.misc.Decibel
import voice.core.playback.misc.VolumeGain
import voice.core.playback.overlay
import voice.core.playback.playstate.PlayStateManager
import voice.core.sleeptimer.SleepTimer
import voice.core.sleeptimer.SleepTimerMode
import voice.core.sleeptimer.SleepTimerMode.TimedWithDuration
import voice.core.sleeptimer.SleepTimerState
import voice.core.ui.CoverBitmapPool
import voice.core.ui.UNKNOWN_TIME_LABEL
import voice.core.ui.formatTime
import voice.core.ui.trackArtworkCoverKey
import voice.features.playbackScreen.batteryOptimization.BatteryOptimization
import voice.features.sleepTimer.SleepTimerViewState
import voice.navigation.Destination
import voice.navigation.Navigator
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@AssistedInject
class BookPlayViewModel(
  private val bookRepository: BookRepository,
  private val currentBookResolver: CurrentBookResolver,
  private val player: PlayerController,
  private val sleepTimer: SleepTimer,
  private val playStateManager: PlayStateManager,
  private val onlinePlaybackCatalog: OnlinePlaybackCatalog,
  @CurrentBookStore
  private val currentBookStoreId: DataStore<BookId?>,
  private val navigator: Navigator,
  private val bookmarkRepository: BookmarkRepo,
  private val volumeGainFormatter: VolumeGainFormatter,
  private val batteryOptimization: BatteryOptimization,
  private val dispatcherProvider: DispatcherProvider,
  private val sidecarReader: TrackSidecarReader,
  @SleepTimerPreferenceStore
  private val sleepTimerPreferenceStore: DataStore<SleepTimerPreference>,
  @ExperimentalPlaybackPersistenceQualifier
  private val experimentalPlaybackPersistenceFeatureFlag: FeatureFlag<Boolean>,
  @KioskModeFeatureFlagQualifier
  private val kioskModeFeatureFlag: FeatureFlag<Boolean>,
  @Assisted
  private val bookId: BookId,
) {

  private val scope = MainScope(dispatcherProvider)

  internal val viewEffects: Flow<BookPlayViewEffect>
    field = MutableSharedFlow<BookPlayViewEffect>(extraBufferCapacity = 1)

  internal val dialogState: State<BookPlayDialogViewState?>
    field = mutableStateOf<BookPlayDialogViewState?>(null)

  /**
   * 在线源取流失败时的原始报错。用窗口而不是 snackbar：源给的原因经常是
   * 一整句业务话术（"同一IP每 30 秒仅可请求 1 次音频，请 26 秒后再试…"），
   * 一闪而过的底部提示根本读不完，也没法复制。
   */
  internal val sourceError: State<BookPlaySourceErrorViewState?>
    field = mutableStateOf<BookPlaySourceErrorViewState?>(null)

  init {
    scope.launch {
      player.pauseIfCurrentBookDifferentFrom(bookId)
      currentBookStoreId.updateData { bookId }
    }
    scope.launch {
      onlinePlaybackCatalog.playbackErrors.collect { error ->
        if (error.bookUri == bookId.value) {
          sourceError.value = BookPlaySourceErrorViewState(error.kind, error.detail)
        }
      }
    }
  }

  @Composable
  fun viewState(
    initialChapter: ChapterId? = null,
    preparation: kotlinx.coroutines.Deferred<Boolean>? = null,
  ): BookPlayViewState? {
    val kioskMode = remember { kioskModeFeatureFlag.get() }
    if (kioskMode) return kioskModeViewState()

    if (onlinePlaybackCatalog.isOnlineBookId(bookId)) {
      return onlineViewState()
    }

    var selected by rememberSaveable(bookId, initialChapter) { mutableStateOf(initialChapter == null) }
    if (initialChapter != null) {
      LaunchedEffect(initialChapter, preparation) {
        // Only bound propagation after seekTo. Large folders can take arbitrarily long to prepare.
        if (preparation?.await() == false) {
          navigator.goBack()
        } else if (!selected) {
          delay(10.seconds)
          if (!selected) navigator.goBack()
        }
      }
    }
    val persistedBook = remember(bookId) {
      bookRepository.flow(bookId).filterNotNull()
    }.collectAsState(initial = null).value ?: return null

    // The position arrives several times per second while playing. It is kept
    // apart from the book flow (which only emits when a position is persisted,
    // a chapter list changes or a setting is edited), so an update never
    // re-assembles the book - for a long book that was an O(chapters) rebuild
    // plus a fresh chapter-name list per tick.
    val livePosition = remember(bookId) {
      bookRepository.positionFlow(bookId)
    }.collectAsState(initial = null).value

    val experimentalPlaybackPersistence = experimentalPlaybackPersistenceFeatureFlag.get()
    val livePlaybackState = if (experimentalPlaybackPersistence) {
      remember(bookId) { player.livePlaybackStateFlow(bookId) }
        .collectAsState(null).value
    } else {
      null
    }
    val managerPlayState by remember {
      playStateManager.playStateFlow
    }.collectAsState()

    val book = if (livePlaybackState != null) {
      persistedBook.overlay(livePlaybackState)
    } else {
      persistedBook
    }
    val playbackRequested = managerPlayState == PlayStateManager.PlayState.Playing

    // WebDAV navigates before playlist assembly. Room can still emit the previous song.
    if (initialChapter != null && !selected) {
      if (book.currentChapter.id != initialChapter) return null
      LaunchedEffect(initialChapter) { selected = true }
    }
    return bookPlayViewState(
      book = book,
      playbackRequested = playbackRequested,
      livePosition = livePosition,
      isLive = livePlaybackState?.isLive == true,
    )
  }

  /**
   * View state of an online book: it is not in room, so the book is fetched
   * from the online catalog once and the live player state overlays it on
   * every change (the live position is the only position an online book has).
   */
  @Composable
  private fun onlineViewState(): BookPlayViewState? {
    val durationsVersion = remember { onlinePlaybackCatalog.durationsVersion }
      .collectAsState().value
    // a settings toggle (skip silence, speed, gain, ...) re-fetches the book,
    // otherwise the synthesized copy stays stale until the next app start and
    // the toggle never appears to take effect. Chapter-window slides are their
    // own version so paging does not have to masquerade as a settings change.
    val settingsVersion = remember { onlinePlaybackCatalog.settingsVersion }
      .collectAsState().value
    val chapterWindowsVersion = remember { onlinePlaybackCatalog.chapterWindowsVersion }
      .collectAsState().value
    // keep showing the previous book while the refetch runs: resetting to null
    // would tear the whole screen (and any open menu) down for one frame
    var baseBook by remember(bookId) { mutableStateOf<Book?>(null) }
    LaunchedEffect(bookId, durationsVersion, settingsVersion, chapterWindowsVersion) {
      // the book may need a moment when it comes from the search stash; the
      // measured durations arrive right after the first stream open, so the
      // book is refetched on every durationsVersion bump and the total times
      // live-update while the chapter is playing
      var attempts = 0
      while (attempts < 10) {
        val book = onlinePlaybackCatalog.book(bookId)
        if (book != null) {
          baseBook = book
          break
        }
        delay(500)
        attempts++
      }
    }
    val resolvingBooks = remember { onlinePlaybackCatalog.resolvingBooks }
      .collectAsState().value
    val livePlaybackState = remember(bookId) {
      player.livePlaybackStateFlow(bookId)
    }.collectAsState(null).value
    val managerPlayState by remember {
      playStateManager.playStateFlow
    }.collectAsState()
    val buffering by remember {
      playStateManager.bufferingFlow
    }.collectAsState()

    val playbackRequested = managerPlayState == PlayStateManager.PlayState.Playing
    // the ring means "the player is waiting for audio": while this book is
    // being resolved, or while playback stalls on the stream. A pause is
    // neither, so it cannot light the ring up.
    val loading = rememberWaitingForAudio(
      resolving = bookId.value in resolvingBooks,
      stalled = playbackRequested && buffering,
    )

    val book = baseBook ?: return null
    val overlaid = livePlaybackState?.let { book.overlay(it) } ?: book
    // the synthesized online book carries no local cover file; the remote
    // cover url from the shelf or search stash is shown instead
    var onlineCover by remember(bookId) { mutableStateOf<String?>(null) }
    var resolvingCover by remember(bookId) { mutableStateOf(true) }
    var paged by remember(bookId) { mutableStateOf(false) }
    LaunchedEffect(bookId) {
      paged = onlinePlaybackCatalog.supportsChapterPaging(bookId)
      try {
        onlineCover = onlinePlaybackCatalog.onlineCover(bookId)
      } catch (e: CancellationException) {
        throw e
      } catch (_: Exception) {
        onlineCover = null
      }
      resolvingCover = false
    }

    return bookPlayViewState(
      book = overlaid,
      playbackRequested = playbackRequested,
      loading = loading,
      coverOverride = onlineCover,
      resolvingCover = resolvingCover,
      paged = paged,
      isLive = livePlaybackState?.isLive == true,
    )
  }

  /**
   * True while [resolving] runs and after playback has been [stalled] for a
   * moment. Short stalls - a seek, the first bytes of a chapter - stay
   * invisible, so the ring only reports a stream that really is not keeping up.
   */
  @Composable
  private fun rememberWaitingForAudio(
    resolving: Boolean,
    stalled: Boolean,
  ): Boolean {
    var waited: Boolean by remember { mutableStateOf(false) }
    LaunchedEffect(stalled) {
      waited = false
      if (stalled) {
        delay(WAITING_FOR_AUDIO_GRACE_MS)
        waited = true
      }
    }
    return resolving || waited
  }

  @Composable
  private fun bookPlayViewState(
    book: Book,
    playbackRequested: Boolean,
    loading: Boolean = false,
    coverOverride: String? = null,
    resolvingCover: Boolean = false,
    livePosition: PlaybackPosition? = null,
    isLive: Boolean = false,
    paged: Boolean = false,
  ): BookPlayViewState {
    val playbackMode = remember { player.playbackModeFlow() }
      .collectAsState(voice.core.playback.PlaybackMode.Sequential).value
    // the live position wins while it still belongs to the chapter the book
    // holds: the book only catches up when a position is persisted, the
    // position flow already carries every tick
    val positionInChapter = livePosition
      ?.takeIf { it.chapterId == book.content.currentChapter }
      ?.positionInChapter
      ?: book.content.positionInChapter
    val currentMark = book.currentChapter.markForPosition(positionInChapter)
    val positionInCurrentMark = if (playbackRequested && currentMark.durationMs > 0) {
      val relativePosition = positionInChapter - currentMark.startMs
      relativePosition.coerceIn(0L, currentMark.durationMs)
    } else {
      positionInChapter - currentMark.startMs
    }

    val sleepTime = remember { sleepTimer.state }.collectAsState().value
    val currentChapterId = book.currentChapter.id
    val online = onlinePlaybackCatalog.isOnlineBookId(bookId)
    var track by remember(bookId) { mutableStateOf<TrackDisplay?>(null) }
    var trackChapterId by remember(bookId) { mutableStateOf<ChapterId?>(null) }
    var cachedArtwork by remember(bookId, currentChapterId) { mutableStateOf<ByteArray?>(null) }
    var chapterCoverUrl by remember(bookId) { mutableStateOf<String?>(null) }
    var subtitlesAvailable by remember(bookId) { mutableStateOf(false) }
    var subtitles by remember(bookId) { mutableStateOf<List<OnlineSubtitleCue>>(emptyList()) }
    var subtitlesLoading by remember(bookId) { mutableStateOf(false) }
    if (!online) {
      LaunchedEffect(bookId, currentChapterId) {
        val cachedCover = try {
          withContext(dispatcherProvider.io) { sidecarReader.cachedCover(bookId, currentChapterId) }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          null
        }
        ensureActive()
        cachedArtwork = cachedCover
        var missing = false
        val display = try {
          withContext(dispatcherProvider.io) {
            val sidecars = sidecarReader.read(bookId, currentChapterId)
            val fresh = sidecars.display()
            missing = sidecars.artworkMissing && fresh.cover == null
            if (cachedCover != null && cachedCover.contentEquals(fresh.cover)) fresh.copy(cover = cachedCover) else fresh
          }
        } catch (e: CancellationException) {
          throw e
        } catch (_: Exception) {
          TrackDisplay()
        }
        ensureActive()
        if (missing) {
          cachedArtwork = null
          CoverBitmapPool.remove(trackArtworkCoverKey(bookId, currentChapterId))
          val _ = voice.core.data.optionalTrackData {
            withContext(dispatcherProvider.io) { sidecarReader.clearCachedCover(bookId, currentChapterId) }
          }
          ensureActive()
        }
        track = display
        trackChapterId = currentChapterId
        if (display.cues.isNotEmpty()) subtitlesAvailable = true
        display.cover?.takeUnless { it === cachedCover }?.let { cover ->
          try {
            withContext(dispatcherProvider.io) { sidecarReader.cacheCover(bookId, currentChapterId, cover) }
          } catch (e: CancellationException) {
            throw e
          } catch (_: Exception) {
            // 缓存封面失败不影响本次展示
          }
        }
      }
    } else {
      LaunchedEffect(bookId) {
        subtitlesAvailable = onlinePlaybackCatalog.subtitlesSupported(bookId)
      }
      LaunchedEffect(bookId, currentChapterId) {
        chapterCoverUrl = onlinePlaybackCatalog.chapterCover(bookId, currentChapterId)
      }
    }
    if (online && subtitlesAvailable) {
      LaunchedEffect(bookId, currentChapterId) {
        subtitlesLoading = true
        subtitles = onlinePlaybackCatalog.subtitles(bookId, currentChapterId)
        subtitlesLoading = false
      }
    }
    // This runs on every position tick (2.5 Hz) during composition. Summing
    // every mark of every chapter was O(chapters) per tick, which stutters on
    // books with thousands of chapters; two marks already settle the answer.
    var markCount = 0
    for (chapter in book.chapters) {
      markCount += chapter.chapterMarks.size
      if (markCount > 1) break
    }
    // A single loaded item may still have a successor supplied on demand.
    val showChapterNavigation = markCount > 1 || paged
    val currentTrack = track?.takeIf { trackChapterId == currentChapterId }
    return BookPlayViewState(
      sleepTimerState = sleepTime.toViewState(),
      playing = playbackRequested,
      title = book.content.name,
      showPreviousNextButtons = showChapterNavigation,
      chapterName = currentMark.name.takeIf { showChapterNavigation },
      // 直播章节没有可信时长（源给 0，且我们不再把窗口长度写回去）：
      // ViewState 要求 duration 为正，这里给一个占位值，直播态不显示进度条
      duration = if (isLive) {
        currentMark.durationMs.milliseconds.coerceAtLeast(1.seconds)
      } else {
        playbackBarDuration(currentMark.durationMs, positionInCurrentMark)
      },
      playedTime = positionInCurrentMark.milliseconds,
      seekTarget = PlaybackSeekTarget(book.id, book.currentChapter.id, currentMark.startMs),
      cover = coverOverride ?: book.content.coverUrl,
      trackArtwork = if (trackChapterId == currentChapterId) {
        track?.cover ?: cachedArtwork
      } else {
        cachedArtwork ?: track?.cover
      },
      // A cached cover is renderable while the sidecar refresh is in flight.
      trackArtworkLoading = if (online) {
        resolvingCover
      } else {
        trackChapterId != currentChapterId && cachedArtwork == null
      },
      chapterCoverUrl = chapterCoverUrl,
      skipSilence = book.content.skipSilence,
      loading = loading,
      playbackMode = playbackMode,
      isLive = isLive,
      subtitlesAvailable = subtitlesAvailable,
      subtitles = if (online) subtitles else currentTrack?.cues.orEmpty(),
      subtitlesLoading = if (online) subtitlesLoading else subtitlesAvailable && currentTrack == null,
      chapterPositionMs = positionInChapter,
    )
  }

  private fun kioskModeViewState(): BookPlayViewState {
    val currentlyPlaying = KioskModeDemoData.currentlyPlaying
    val book = KioskModeDemoData.currentlyPlayingBook
    return BookPlayViewState(
      sleepTimerState = BookPlayViewState.SleepTimerViewState.Disabled,
      playing = true,
      title = currentlyPlaying.title,
      showPreviousNextButtons = true,
      chapterName = currentlyPlaying.chapter,
      duration = 14.hours + 27.minutes,
      playedTime = 10.hours + 24.minutes,
      cover = book.coverUrl,
      skipSilence = false,
    )
  }

  fun dismissDialog() {
    Logger.d("dismissDialog")
    dialogState.value = null
  }

  fun dismissSourceError() {
    Logger.d("dismissSourceError")
    sourceError.value = null
  }

  fun onAcceptSleepTime(time: Int) {
    updateSleepTimeViewState {
      // Remember the duration the user picked (preset or custom) so the custom
      // row shows it next time instead of resetting to the default.
      sleepTimerPreferenceStore.updateData { preference ->
        preference.copy(duration = time.minutes)
      }
      val book = currentBook() ?: return@updateSleepTimeViewState null
      scope.launch {
        bookmarkRepository.addBookmarkAtBookPosition(
          book = book,
          setBySleepTimer = true,
          title = null,
        )
      }
      sleepTimer.enable(TimedWithDuration(time.minutes))
      null
    }
  }

  fun onAcceptSleepAtEndOfChapter() {
    updateSleepTimeViewState {
      sleepTimer.enable(SleepTimerMode.EndOfChapter)
      null
    }
  }

  private fun updateSleepTimeViewState(update: suspend (SleepTimerViewState) -> SleepTimerViewState?) {
    scope.launch {
      val current = dialogState.value
      val updated: SleepTimerViewState? = if (current is BookPlayDialogViewState.SleepTimer) {
        update(current.viewState)
      } else {
        update(SleepTimerViewState(sleepTimerPreferenceStore.data.first().duration.inWholeMinutes.toInt()))
      }
      dialogState.value = updated?.let(BookPlayDialogViewState::SleepTimer)
    }
  }

  fun onPlaybackSpeedChanged(speed: Float) {
    dialogState.value = BookPlayDialogViewState.SpeedDialog(speed)
    player.setSpeed(speed)
  }

  fun onVolumeGainChanged(gain: Decibel) {
    dialogState.value = volumeGainDialogViewState(gain)
    player.setGain(gain)
  }

  fun onSkipIntroOutroIconClick() {
    scope.launch {
      val content = currentBook()?.content ?: return@launch
      dialogState.value = BookPlayDialogViewState.SkipDialog(
        skipIntroSeconds = content.skipIntro / MILLIS_PER_SECOND,
        skipOutroSeconds = content.skipOutro / MILLIS_PER_SECOND,
      )
    }
  }

  fun onSkipIntroChanged(seconds: Long) {
    val seconds = seconds.coerceAtLeast(0L)
    val state = dialogState.value as? BookPlayDialogViewState.SkipDialog ?: return
    dialogState.value = state.copy(skipIntroSeconds = seconds)
    player.setSkipIntro(seconds * MILLIS_PER_SECOND)
  }

  fun onSkipOutroChanged(seconds: Long) {
    val seconds = seconds.coerceAtLeast(0L)
    val state = dialogState.value as? BookPlayDialogViewState.SkipDialog ?: return
    dialogState.value = state.copy(skipOutroSeconds = seconds)
    player.setSkipOutro(seconds * MILLIS_PER_SECOND)
  }

  fun next() {
    player.next()
  }

  fun cyclePlaybackMode() {
    player.cyclePlaybackMode()
  }

  fun previous() {
    player.previous()
  }

  fun playPause() {
    if (playStateManager.playState != PlayStateManager.PlayState.Playing) {
      scope.launch {
        if (batteryOptimization.shouldRequest()) {
          viewEffects.tryEmit(BookPlayViewEffect.RequestIgnoreBatteryOptimization)
          batteryOptimization.onBatteryOptimizationsRequested()
        }
      }
    }
    player.playPause()
  }

  fun rewind() {
    player.rewind()
  }

  fun fastForward() {
    player.fastForward()
  }

  fun onCloseClick() {
    navigator.goBack()
  }

  fun onCurrentChapterClick() {
    scope.launch {
      val book = currentBook() ?: return@launch
      // the running totals keep this linear. Summing up all previous chapters
      // for every entry is too slow for books with hundreds of chapters.
      var previousMarks = 0
      var previousDuration = 0L
      // once a chapter without a duration is behind us, every following start
      // time is only a partial sum and would be misleadingly small
      var previousDurationsKnown = true
      val items = book.chapters.flatMap { chapter ->
        val firstMarkNumber = previousMarks + 1
        val chapterStart = previousDuration
        val chapterStartKnown = previousDurationsKnown
        previousMarks += chapter.chapterMarks.count()
        previousDuration += chapter.duration
        if (chapter.duration <= 0L) {
          previousDurationsKnown = false
        }
        chapter.chapterMarks.mapIndexed { markIndex, chapterMark ->
          BookPlayDialogViewState.SelectChapterDialog.ItemViewState(
            target = PlaybackSeekTarget(book.id, chapter.id, chapterMark.startMs),
            number = firstMarkNumber + markIndex,
            name = chapterMark.name ?: "",
            active = chapterMark == book.currentMark && chapter == book.currentChapter,
            time = if (chapterStartKnown) {
              formatTime(chapterStart + chapterMark.startMs)
            } else {
              UNKNOWN_TIME_LABEL
            },
          )
        }
      }
      dialogState.value = BookPlayDialogViewState.SelectChapterDialog(
        items = items,
        ranges = chapterRanges(
          itemCount = items.size,
          activeItemIndex = items.indexOfFirst { it.active },
        ),
      )
    }
  }

  fun onChapterClick(target: PlaybackSeekTarget) {
    scope.launch {
      val book = currentBook() ?: return@launch
      if (book.id != target.bookId) return@launch
      val chapter = book.chapters.firstOrNull { it.id == target.chapterId }
      if (chapter != null && chapter.chapterMarks.any { it.startMs == target.markStartMs }) {
        player.setPosition(book = book, chapterId = chapter.id, positionInChapterMs = target.markStartMs)
      }
      dialogState.value = null
    }
  }

  fun onPlaybackSpeedIconClick() {
    scope.launch {
      val playbackSpeed = currentBook()?.content?.playbackSpeed ?: return@launch
      dialogState.value = BookPlayDialogViewState.SpeedDialog(playbackSpeed)
    }
  }

  fun onVolumeGainIconClick() {
    scope.launch {
      val content = currentBook()?.content ?: return@launch
      dialogState.value = volumeGainDialogViewState(Decibel(content.gain))
    }
  }

  private fun volumeGainDialogViewState(gain: Decibel): BookPlayDialogViewState.VolumeGainDialog {
    return BookPlayDialogViewState.VolumeGainDialog(
      gain = gain,
      maxGain = VolumeGain.MAX_GAIN,
      valueFormatted = volumeGainFormatter.format(gain),
    )
  }

  fun onBookmarkClick() {
    navigator.goTo(Destination.Bookmarks(bookId))
  }

  fun onBookmarkLongClick() {
    scope.launch {
      val book = currentBookResolver.bookAtPlaybackPosition(bookId) ?: return@launch
      bookmarkRepository.addBookmarkAtBookPosition(
        book = book,
        title = null,
        setBySleepTimer = false,
      )
      viewEffects.tryEmit(BookPlayViewEffect.BookmarkAdded)
    }
  }

  fun seekTo(
    position: Duration,
    target: PlaybackSeekTarget? = null,
  ) {
    scope.launch {
      val book = currentBook() ?: return@launch
      if (target != null) {
        if (target.bookId != book.id) return@launch
        if (currentBookStoreId.data.first() != target.bookId) return@launch
        val chapter = book.chapters.firstOrNull { it.id == target.chapterId } ?: return@launch
        val live = player.livePlaybackState()
        if (live != null) {
          if (live.bookId != target.bookId || live.chapterId != target.chapterId || live.positionMs < 0L) return@launch
          if (chapter.markForPosition(live.positionMs).startMs != target.markStartMs) return@launch
        } else {
          if (book.content.currentChapter != target.chapterId) return@launch
          if (chapter.markForPosition(book.content.positionInChapter).startMs != target.markStartMs) return@launch
        }
        player.setPosition(
          book = book,
          chapterId = target.chapterId,
          positionInChapterMs = target.markStartMs + position.inWholeMilliseconds,
        )
        return@launch
      }
      val currentChapter = book.currentChapter
      val currentMark = currentChapter.markForPosition(book.content.positionInChapter)
      player.setPosition(
        book = book,
        chapterId = currentChapter.id,
        positionInChapterMs = currentMark.startMs + position.inWholeMilliseconds,
      )
    }
  }

  fun toggleSleepTimer() {
    scope.launch {
      Logger.d("toggleSleepTimer while active=${sleepTimer.state.value}")
      if (sleepTimer.state.value.enabled) {
        sleepTimer.disable()
        dialogState.value = null
      } else {
        dialogState.value = BookPlayDialogViewState.SleepTimer(
          viewState = SleepTimerViewState(
            customSleepTime = sleepTimerPreferenceStore.data.first().duration.inWholeMinutes.toInt(),
          ),
        )
      }
    }
  }

  fun onBatteryOptimizationRequested() {
    navigator.goTo(Destination.BatteryOptimization)
  }

  fun toggleSkipSilence() {
    scope.launch {
      val skipSilence = currentBook()?.content?.skipSilence ?: return@launch
      player.skipSilence(!skipSilence)
    }
  }

  private suspend fun currentBook(): Book? {
    return currentBookResolver.book(bookId)
  }

  @AssistedFactory
  interface Factory {
    fun create(bookId: BookId): BookPlayViewModel
  }
}

private fun SleepTimerState.toViewState(): BookPlayViewState.SleepTimerViewState = when (this) {
  SleepTimerState.Disabled -> BookPlayViewState.SleepTimerViewState.Disabled
  is SleepTimerState.Enabled.WithDuration -> BookPlayViewState.SleepTimerViewState.Enabled.WithDuration(this.leftDuration)
  SleepTimerState.Enabled.WithEndOfChapter -> BookPlayViewState.SleepTimerViewState.Enabled.WithEndOfChapter
}

/**
 * How long playback may wait for the stream before the loading ring shows up.
 * Seeks and chapter starts resolve after a few hundred milliseconds; a source
 * that hangs keeps the ring on instead of looking like a pause.
 */
private const val WAITING_FOR_AUDIO_GRACE_MS = 700L

/**
 * The progress bar duration of a chapter. The view state requires a positive
 * duration and the slider divides by it, but a chapter of unknown duration
 * (a filename-only import) reports 0: give the bar at least the played
 * position so it shows a full bar instead of crashing. The real duration
 * heals in as soon as the chapter plays.
 */
internal fun playbackBarDuration(
  markDurationMs: Long,
  playedMs: Long,
): Duration {
  return markDurationMs.milliseconds
    .coerceAtLeast((playedMs + 1_000).milliseconds)
    .coerceAtLeast(1.seconds)
}
