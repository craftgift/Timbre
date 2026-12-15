package voice.features.playbackScreen

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import voice.core.collectionSave.CapturedTrack
import voice.core.collectionSave.SaveResult
import voice.core.collectionSave.SaveTarget
import voice.core.collectionSave.TrackSaver
import voice.core.common.rootGraphAs
import voice.core.data.BookId
import voice.core.strings.R
import voice.core.webdav.DavSaveService

@ContributesTo(AppScope::class)
interface SaveActionGraph {
  val saveDav: DavSaveService
  val trackSaver: TrackSaver
}

// A null track means the user long-pressed to change the folder only.
private data class FolderRequest(
  val track: CapturedTrack?,
  val current: String?,
  val pickingLocal: Boolean = false,
)

internal class SaveNotice(
  override val message: String,
  val success: Boolean,
) : SnackbarVisuals {
  override val actionLabel: String? = null
  override val withDismissAction = false
  override val duration = SnackbarDuration.Short
}

@Composable
internal fun rememberSaveAction(
  bookId: BookId,
  seekTarget: PlaybackSeekTarget?,
  snackbar: SnackbarHostState,
): (Boolean) -> Unit {
  val graph = rootGraphAs<SaveActionGraph>()
  val resources = LocalResources.current
  val scope = rememberCoroutineScope()
  var request by retain(bookId.value) { mutableStateOf<FolderRequest?>(null) }
  var resolving by remember(bookId) { mutableStateOf(false) }

  fun notify(
    message: Int,
    vararg args: String,
  ) {
    val text = resources.getString(message, *args)
    val success = message == R.string.save_action_saved || message == R.string.save_action_selected
    scope.launch { val _ = snackbar.showSnackbar(SaveNotice(text, success)) }
  }

  /** Returns false when another save is still in flight and the block was not accepted. */
  fun resolve(block: suspend (TrackSaver) -> Unit): Boolean {
    if (resolving) return false
    resolving = true
    scope.launch {
      try {
        block(graph.trackSaver)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        notify(SaveResult.failure(e).messageId())
      } finally {
        resolving = false
      }
    }
    return true
  }

  suspend fun save(
    saver: TrackSaver,
    track: CapturedTrack,
    target: SaveTarget,
  ) {
    val job = saver.save(track, target)
    val result = try {
      job.await()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      SaveResult.failure(e)
    }
    if (result == SaveResult.CONFLICT) {
      notify(R.string.save_action_conflict, track.title)
    } else {
      notify(result.messageId(), target.label)
    }
  }

  fun choose(select: suspend (TrackSaver) -> SaveTarget) {
    val pending = request ?: return
    val accepted = resolve { saver ->
      // Cleared only once the resolve guard has accepted this block: a choose
      // racing an in-flight save would otherwise lose the pending request.
      request = null
      val folder = select(saver)
      if (pending.track == null) {
        notify(R.string.save_action_selected, folder.label)
      } else {
        save(saver, pending.track, folder)
      }
    }
    if (!accepted) {
      // 上一个保存还在跑：把选择面板恢复可见并提示，而不是把用户刚选好的
      // 文件夹静默吞掉（否则面板已关、保存也没发生，流程就死住了）。
      request = pending.copy(pickingLocal = false)
      notify(R.string.save_action_running)
    }
  }

  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (request?.pickingLocal == true) {
      if (uri == null) request = null else choose { it.select(uri) }
    }
  }
  val pending = request
  if (pending != null && !pending.pickingLocal) {
    SaveFolderSheet(
      current = pending.current,
      dav = graph.saveDav,
      onLocal = {
        request = pending.copy(pickingLocal = true)
        try {
          picker.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
          request = null
          notify(R.string.save_action_picker_missing)
        }
      },
      onDav = { folder -> choose { it.select(folder) } },
      onDismiss = { request = null },
    )
  }

  return { changeFolder ->
    if (request == null) {
      val accepted = resolve { saver ->
        if (changeFolder) {
          request = FolderRequest(null, saver.current()?.label)
          return@resolve
        }
        val track = seekTarget?.takeIf { it.bookId == bookId }?.let {
          graph.trackSaver.capture(bookId, it.chapterId)
        }
        if (track == null) {
          notify(R.string.save_action_unavailable)
          return@resolve
        }
        val folder = saver.current()
        if (folder == null) request = FolderRequest(track, null) else save(saver, track, folder)
      }
      if (!accepted) notify(R.string.save_action_running)
    }
  }
}

private fun SaveResult.messageId(): Int = when (this) {
  SaveResult.SAVED -> R.string.save_action_saved
  SaveResult.PARTIAL -> R.string.save_action_partial
  SaveResult.RUNNING -> R.string.save_action_running
  SaveResult.CONFLICT -> R.string.save_folder_conflict
  SaveResult.AUTH -> R.string.save_folder_auth
  SaveResult.CHANGED -> R.string.save_folder_changed
  SaveResult.UNSUPPORTED -> R.string.save_action_unsupported
  SaveResult.UNWRITABLE -> R.string.save_action_unwritable
  SaveResult.NETWORK -> R.string.save_folder_network
  SaveResult.FAILED -> R.string.save_action_failed
}
