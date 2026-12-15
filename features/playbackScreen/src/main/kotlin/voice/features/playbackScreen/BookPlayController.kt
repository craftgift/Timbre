package voice.features.playbackScreen

import android.content.Context
import android.content.res.Configuration.ORIENTATION_LANDSCAPE
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.navigation3.runtime.NavEntry
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.IntoSet
import dev.zacsweers.metro.Provides
import kotlinx.coroutines.withTimeoutOrNull
import voice.core.common.rootGraphAs
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.online.OnlinePlaybackErrorKind
import voice.core.online.OnlineUri
import voice.core.playback.PlaybackMode
import voice.features.playbackScreen.view.BookPlayLoading
import voice.features.playbackScreen.view.BookPlayView
import voice.features.sleepTimer.SleepTimerDialog
import voice.navigation.Destination
import voice.navigation.NavEntryProvider
import voice.core.strings.R as StringsR

internal fun BookId.supportsSaveAction(): Boolean = OnlineUri.parseBookUri(value)?.source?.startsWith("jdr:") == true ||
  value.startsWith("http://", ignoreCase = true) || value.startsWith("https://", ignoreCase = true)

@Composable
fun BookPlayScreen(
  bookId: BookId,
  initialChapter: ChapterId? = null,
  preparation: kotlinx.coroutines.Deferred<Boolean>? = null,
) {
  val viewModel = retain(bookId.value) {
    rootGraphAs<BookPlayGraph>()
      .bookPlayViewModelFactory
      .create(bookId)
  }
  val snackbarHostState = remember { SnackbarHostState() }
  var requestedFrom by remember(bookId) { mutableStateOf<PlaybackMode?>(null) }
  val context = androidx.compose.ui.platform.LocalContext.current
  val resources = LocalResources.current
  val dialogState = viewModel.dialogState.value
  val viewState = viewModel.viewState(initialChapter, preparation)
  val saveAction = rememberSaveAction(bookId, viewState?.seekTarget, snackbarHostState)
  val showSaveAction = remember(bookId) { bookId.supportsSaveAction() }
  val bookmarkAddedMessage = stringResource(StringsR.string.bookmark_added_snackbar)
  val batteryOptimizationMessage = stringResource(StringsR.string.playback_battery_optimization_rationale)
  val batteryOptimizationAction = stringResource(StringsR.string.playback_battery_optimization_action)
  val onlineNetworkErrorMessage = stringResource(
    if (hasNetwork(context)) {
      StringsR.string.playback_online_error_network
    } else {
      StringsR.string.playback_online_error_offline
    },
  )
  val onlineAuthErrorMessage = stringResource(StringsR.string.playback_online_error_auth)
  val onlineContentErrorMessage = stringResource(StringsR.string.playback_online_error_content)
  LaunchedEffect(viewModel) {
    viewModel.viewEffects.collect { viewEffect ->
      when (viewEffect) {
        BookPlayViewEffect.BookmarkAdded -> {
          snackbarHostState.showSnackbar(message = bookmarkAddedMessage)
        }
        BookPlayViewEffect.RequestIgnoreBatteryOptimization -> {
          val result = snackbarHostState.showSnackbar(
            message = batteryOptimizationMessage,
            duration = SnackbarDuration.Long,
            actionLabel = batteryOptimizationAction,
          )
          if (result == SnackbarResult.ActionPerformed) {
            viewModel.onBatteryOptimizationRequested()
          }
        }
      }
    }
  }
  // 取流失败走窗口而不是 snackbar：源给的常常是一整句业务话术，底部
  // 一闪而过既读不完也复制不了。
  val sourceError = viewModel.sourceError.value
  if (sourceError != null) {
    SourceErrorDialog(
      state = sourceError,
      fallbackMessage = when (sourceError.kind) {
        OnlinePlaybackErrorKind.NETWORK -> onlineNetworkErrorMessage
        OnlinePlaybackErrorKind.AUTH -> onlineAuthErrorMessage
        OnlinePlaybackErrorKind.CONTENT -> onlineContentErrorMessage
      },
      onDismiss = viewModel::dismissSourceError,
    )
  }
  if (viewState == null) {
    // the book is not there yet: without this the screen stays empty while it
    // is assembled, and the errors of that fetch have no host to show up in
    BookPlayLoading(snackbarHostState = snackbarHostState)
    return
  }
  LaunchedEffect(viewState.playbackMode) {
    val previous = requestedFrom ?: return@LaunchedEffect
    requestedFrom = null
    if (previous == viewState.playbackMode) return@LaunchedEffect
    val message = when (viewState.playbackMode) {
      PlaybackMode.Sequential -> StringsR.string.playback_mode_changed_sequential
      PlaybackMode.Shuffle -> StringsR.string.playback_mode_changed_shuffle
      PlaybackMode.RepeatAll -> StringsR.string.playback_mode_changed_repeat_all
    }
    val _ = withTimeoutOrNull(1800L) { snackbarHostState.showSnackbar(SaveNotice(resources.getString(message), true)) }
  }
  BookPlayView(
    viewState,
    bookId = bookId,
    onPlayClick = viewModel::playPause,
    onFastForwardClick = viewModel::fastForward,
    onRewindClick = viewModel::rewind,
    onSeek = { position -> viewModel.seekTo(position, viewState.seekTarget) },
    onBookmarkClick = viewModel::onBookmarkClick,
    onBookmarkLongClick = viewModel::onBookmarkLongClick,
    onSkipSilenceClick = viewModel::toggleSkipSilence,
    onSleepTimerClick = viewModel::toggleSleepTimer,
    onVolumeBoostClick = viewModel::onVolumeGainIconClick,
    onSkipIntroOutroClick = viewModel::onSkipIntroOutroIconClick,
    onSpeedChangeClick = viewModel::onPlaybackSpeedIconClick,
    onPlaybackModeClick = {
      requestedFrom = viewState.playbackMode
      viewModel.cyclePlaybackMode()
    },
    onSaveAction = if (showSaveAction) saveAction else null,
    onCloseClick = viewModel::onCloseClick,
    onSkipToNext = viewModel::next,
    onSkipToPrevious = viewModel::previous,
    onCurrentChapterClick = viewModel::onCurrentChapterClick,
    useLandscapeLayout = LocalConfiguration.current.orientation == ORIENTATION_LANDSCAPE,
    snackbarHostState = snackbarHostState,
  )
  if (dialogState != null) {
    when (dialogState) {
      is BookPlayDialogViewState.SpeedDialog -> {
        SpeedDialog(dialogState, viewModel)
      }
      is BookPlayDialogViewState.VolumeGainDialog -> {
        VolumeGainDialog(dialogState, viewModel)
      }
      is BookPlayDialogViewState.SkipDialog -> {
        SkipDialog(dialogState, viewModel)
      }
      is BookPlayDialogViewState.SelectChapterDialog -> {
        SelectChapterDialog(dialogState, viewModel)
      }
      is BookPlayDialogViewState.SleepTimer -> {
        SleepTimerDialog(
          viewState = dialogState.viewState,
          onDismiss = viewModel::dismissDialog,
          onAcceptSleepTime = viewModel::onAcceptSleepTime,
          onAcceptSleepAtEndOfChapter = viewModel::onAcceptSleepAtEndOfChapter,
        )
      }
    }
  }
}

private fun hasNetwork(context: Context): Boolean {
  val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
  val network = manager.activeNetwork ?: return false
  val capabilities = manager.getNetworkCapabilities(network) ?: return false
  return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

@ContributesTo(AppScope::class)
interface BookPlayGraph {
  val bookPlayViewModelFactory: BookPlayViewModel.Factory
}

@ContributesTo(AppScope::class)
interface BookPlayProvider {

  @Provides
  @IntoSet
  fun bookPlayNavEntryProvider(): NavEntryProvider<*> = NavEntryProvider<Destination.Playback> { key ->
    NavEntry(key) {
      BookPlayScreen(bookId = key.bookId, initialChapter = key.initialChapter, preparation = key.preparation)
    }
  }
}
