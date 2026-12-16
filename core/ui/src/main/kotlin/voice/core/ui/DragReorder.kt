package voice.core.ui

import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp

/**
 * The vertical reorder gesture shared by settings lists: remembers the row
 * being dragged, how far it moved, and which neighbour it currently overlaps.
 *
 * The owner decides whether a crossing actually swaps rows (for example only
 * two rows of the same kind), and calls [afterSwap] only when it did.
 */
@Stable
public class VerticalDragReorderState {
  public var draggingKey: String? by mutableStateOf(null)
    private set

  public var dragOffset: Float by mutableFloatStateOf(0f)
    private set

  public data class Crossing(
    val draggedKey: String,
    val targetKey: String,
    /** Offset correction that keeps the dragged row under the finger after the swap. */
    val offsetCorrection: Float,
  )

  public fun start(key: String) {
    // A second finger on another handle must not replace the active drag while
    // the first gesture keeps sending deltas.
    if (draggingKey != null) return
    draggingKey = key
    dragOffset = 0f
  }

  /** Adds [deltaY] and returns the visible row the dragged one now overlaps, if any. */
  public fun dragBy(
    deltaY: Float,
    listState: LazyListState,
  ): Crossing? {
    val key = draggingKey ?: return null
    dragOffset += deltaY
    val info = listState.layoutInfo.visibleItemsInfo
    val mine = info.firstOrNull { it.key == key } ?: return null
    val center = mine.offset + mine.size / 2f + dragOffset
    val target = info.firstOrNull {
      it.key != key && center >= it.offset && center < it.offset + it.size
    } ?: return null
    val targetKey = target.key as? String ?: return null
    return Crossing(key, targetKey, (mine.offset - target.offset).toFloat())
  }

  public fun afterSwap(crossing: Crossing) {
    dragOffset += crossing.offsetCorrection
  }

  /** Ends the drag and returns the key that was dragged, or null when none was active. */
  public fun finish(): String? {
    val key = draggingKey ?: return null
    draggingKey = null
    dragOffset = 0f
    return key
  }
}

/** Drag handle: a plain Box so it never competes with a switch or button beside it. */
@Composable
public fun DragHandle(
  onDragStart: () -> Unit,
  onDrag: (Float) -> Unit,
  onDragEnd: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val currentStart by rememberUpdatedState(onDragStart)
  val currentDrag by rememberUpdatedState(onDrag)
  val currentEnd by rememberUpdatedState(onDragEnd)
  Box(
    modifier = modifier
      .size(40.dp)
      .pointerInput(Unit) {
        detectDragGestures(
          onDragStart = { currentStart() },
          onDragEnd = { currentEnd() },
          onDragCancel = { currentEnd() },
          onDrag = { change, amount ->
            change.consume()
            currentDrag(amount.y)
          },
        )
      },
    contentAlignment = Alignment.Center,
  ) {
    Text("≡", style = MaterialTheme.typography.titleLarge)
  }
}
