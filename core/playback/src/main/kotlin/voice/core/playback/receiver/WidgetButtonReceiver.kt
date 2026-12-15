package voice.core.playback.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import voice.core.common.rootGraphAs
import voice.core.logging.api.Logger
import voice.core.playback.PlayerController
import kotlin.time.Duration.Companion.seconds

class WidgetButtonReceiver : BroadcastReceiver() {

  private val scope = MainScope()

  @Inject
  lateinit var player: PlayerController

  override fun onReceive(
    context: Context,
    intent: Intent?,
  ) {
    val action = Action.parse(intent)
    Logger.d("onReceive ${intent?.action}. Parsed to $action")
    action ?: return

    rootGraphAs<Graph>().inject(this)

    val result = goAsync()
    scope.launch {
      try {
        withTimeout(20.seconds) {
          player.awaitConnect()
          when (action) {
            Action.PlayPause -> player.playPause()
            Action.NextChapter -> {
              player.next()
              player.play()
            }
            Action.PreviousChapter -> {
              player.previous()
              player.play()
            }
          }
        }
      } finally {
        result.finish()
      }
    }
  }

  @ContributesTo(AppScope::class)
  interface Graph {
    fun inject(target: WidgetButtonReceiver)
  }

  companion object {

    private const val ACTION_KEY = "action"
    private const val WIDGET_ACTION = "voice.WidgetAction"

    fun pendingIntent(
      context: Context,
      action: Action,
    ): PendingIntent? {
      val intent = Intent(WIDGET_ACTION)
        .setComponent(ComponentName(context, WidgetButtonReceiver::class.java))
        .putExtra(ACTION_KEY, action.name)
      return PendingIntent.getBroadcast(
        context,
        action.ordinal,
        intent,
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      )
    }
  }

  enum class Action {
    PlayPause,
    NextChapter,
    PreviousChapter,
    ;

    companion object {
      fun parse(intent: Intent?): Action? {
        return when (intent?.action) {
          WIDGET_ACTION -> {
            when (val name = intent.getStringExtra(ACTION_KEY)) {
              // Widgets already placed before the next/previous switch keep
              // their old PendingIntent extras until the launcher refreshes.
              "FastForward" -> NextChapter
              "Rewind" -> PreviousChapter
              else -> entries.find { it.name == name }
            }
          }
          else -> null
        }
      }
    }
  }
}
