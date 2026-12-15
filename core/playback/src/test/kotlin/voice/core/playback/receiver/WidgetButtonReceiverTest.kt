package voice.core.playback.receiver

import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WidgetButtonReceiverTest {

  private fun widgetIntent(action: String?): Intent = Intent("voice.WidgetAction").apply {
    if (action != null) putExtra("action", action)
  }

  @Test
  fun `parses current widget actions`() {
    assertEquals(
      WidgetButtonReceiver.Action.PlayPause,
      WidgetButtonReceiver.Action.parse(widgetIntent("PlayPause")),
    )
    assertEquals(
      WidgetButtonReceiver.Action.NextChapter,
      WidgetButtonReceiver.Action.parse(widgetIntent("NextChapter")),
    )
    assertEquals(
      WidgetButtonReceiver.Action.PreviousChapter,
      WidgetButtonReceiver.Action.parse(widgetIntent("PreviousChapter")),
    )
  }

  @Test
  fun `keeps old widget pending intents working`() {
    assertEquals(
      WidgetButtonReceiver.Action.NextChapter,
      WidgetButtonReceiver.Action.parse(widgetIntent("FastForward")),
    )
    assertEquals(
      WidgetButtonReceiver.Action.PreviousChapter,
      WidgetButtonReceiver.Action.parse(widgetIntent("Rewind")),
    )
  }

  @Test
  fun `ignores foreign or missing actions`() {
    assertNull(WidgetButtonReceiver.Action.parse(widgetIntent(null)))
    assertNull(WidgetButtonReceiver.Action.parse(widgetIntent("Unknown")))
    assertNull(WidgetButtonReceiver.Action.parse(Intent("voice.Other")))
  }
}
