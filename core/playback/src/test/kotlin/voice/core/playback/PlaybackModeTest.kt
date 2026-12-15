package voice.core.playback

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.test.core.app.ApplicationProvider.getApplicationContext
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import voice.core.data.BookId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class PlaybackModeTest {

  private val mainDispatcher = UnconfinedTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(mainDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `mode cycles sequential shuffle repeat all sequential`() {
    assertEquals(PlaybackMode.Shuffle, PlaybackMode.Sequential.next())
    assertEquals(PlaybackMode.RepeatAll, PlaybackMode.Shuffle.next())
    assertEquals(PlaybackMode.Sequential, PlaybackMode.RepeatAll.next())
  }

  @Test
  fun `stored ordinals map back with a sequential fallback`() {
    assertEquals(PlaybackMode.Sequential, 0.toPlaybackMode())
    assertEquals(PlaybackMode.Shuffle, 1.toPlaybackMode())
    assertEquals(PlaybackMode.RepeatAll, 2.toPlaybackMode())
    assertEquals(PlaybackMode.Sequential, (-1).toPlaybackMode())
    assertEquals(PlaybackMode.Sequential, 99.toPlaybackMode())
  }

  @Test
  fun `mode flow reports the current book's own mode, not a global one`() = runTest {
    val bookA = BookId("a")
    val bookB = BookId("b")
    val currentBook = MemoryDataStore<BookId?>(null)
    val modes = MemoryDataStore(
      mapOf(
        bookA.value to PlaybackMode.Shuffle.ordinal,
        bookB.value to PlaybackMode.RepeatAll.ordinal,
      ),
    )
    val controller = PlayerController(
      context = mockk(),
      currentBookStoreId = currentBook,
      playbackModes = modes,
      contentRepo = mockk(),
      mediaItemProvider = mockk(),
      onlinePlaybackCatalog = mockk(),
    )
    val flow = controller.playbackModeFlow()

    assertEquals(PlaybackMode.Sequential, flow.first())
    currentBook.updateData { bookA }
    assertEquals(PlaybackMode.Shuffle, flow.first())
    currentBook.updateData { bookB }
    assertEquals(PlaybackMode.RepeatAll, flow.first())
  }

  @Test
  fun `Media3 navigation uses shuffle order and repeat all wraps the list`() {
    val player = TestExoPlayerBuilder(getApplicationContext<Application>()).build()
    try {
      player.setMediaItems(List(3) { MediaItem.fromUri("https://example.com/$it.mp3") })
      assertEquals(PlaybackMode.Sequential, player.playbackMode())
      player.seekTo(2, 0)
      assertEquals(C.INDEX_UNSET, player.nextMediaItemIndex)

      player.applyPlaybackMode(PlaybackMode.Shuffle)
      player.setShuffleOrder(DefaultShuffleOrder(intArrayOf(2, 0, 1), 0L))
      assertTrue(player.shuffleModeEnabled)
      assertEquals(Player.REPEAT_MODE_OFF, player.repeatMode)
      assertEquals(PlaybackMode.Shuffle, player.playbackMode())
      assertEquals(0, player.nextMediaItemIndex)
      player.seekTo(0, 0)
      assertEquals(2, player.previousMediaItemIndex)

      player.applyPlaybackMode(PlaybackMode.RepeatAll)
      assertFalse(player.shuffleModeEnabled)
      assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
      assertEquals(PlaybackMode.RepeatAll, player.playbackMode())
      assertEquals(1, player.nextMediaItemIndex)
      assertEquals(2, player.previousMediaItemIndex)
      player.seekTo(2, 0)
      assertEquals(0, player.nextMediaItemIndex)

      player.applyPlaybackMode(PlaybackMode.Sequential)
      assertFalse(player.shuffleModeEnabled)
      assertEquals(Player.REPEAT_MODE_OFF, player.repeatMode)
      assertEquals(C.INDEX_UNSET, player.nextMediaItemIndex)
    } finally {
      player.release()
    }
  }
}
