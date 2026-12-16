package voice.app

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.common.rootGraphAs
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterId
import voice.core.data.repo.BookContentRepo
import voice.core.data.repo.ChapterRepo
import voice.core.data.store.AutoRewindAmountStore
import voice.core.data.store.CurrentBookStore
import voice.core.playback.PlayerController
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

@RunWith(AndroidJUnit4::class)
class AppLaunchRegressionDeviceTest {
  @Inject lateinit var playerController: PlayerController

  @Inject lateinit var contents: BookContentRepo

  @Inject lateinit var chapters: ChapterRepo
  @field:[Inject CurrentBookStore] lateinit var currentBook: DataStore<BookId?>
  @field:[Inject AutoRewindAmountStore] lateinit var rewind: DataStore<Int>

  @Test
  fun APP01_shortcutRecreationDoesNotReplayPausedBook() = runBlocking {
    val context = ApplicationProvider.getApplicationContext<Context>()
    assertEquals("app.timbre.audiobook.validation", context.packageName)
    rootGraphAs<TestGraph>().inject(this@AppLaunchRegressionDeviceTest)
    rewind.updateData { 0 }
    val id = BookId("audit-shortcut-${UUID.randomUUID()}")
    val file = File(context.filesDir, "audit-shortcut-${UUID.randomUUID()}.wav")
    writeWave(file)
    val chapterId = ChapterId(file.toUri())
    chapters.put(
      Chapter(
        id = chapterId,
        name = "Audit shortcut audio",
        duration = 60_000L,
        fileLastModified = Instant.EPOCH,
        fileSize = file.length(),
        markData = emptyList(),
      ),
    )
    contents.put(
      BookContent(
        id, 1f, false, true, Instant.EPOCH, "Audit", "Audit shortcut", Instant.now(),
        listOf(
          chapterId,
        ),
        chapterId, 0L, null, 0f, null, null, null, null,
      ),
    )
    currentBook.updateData { id }
    val scenario = ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java).setAction("playCurrent"))
    try {
      val controller = withContext(Dispatchers.Main) { withTimeout(15_000L) { playerController.awaitConnect() } }
      assertTrue("A real MediaController must connect", controller != null)
      val ready = CountDownLatch(1)
      withContext(Dispatchers.Main) {
        if (controller!!.playWhenReady) {
          ready.countDown()
        } else {
          controller.addListener(object : androidx.media3.common.Player.Listener {
            override fun onPlayWhenReadyChanged(
              playWhenReady: Boolean,
              reason: Int,
            ) {
              if (playWhenReady) {
                ready.countDown()
                controller.removeListener(this)
              }
            }
          })
        }
      }
      assertTrue("Shortcut must request actual playback", ready.await(15, TimeUnit.SECONDS))
      withContext(Dispatchers.Main) { controller!!.pause() }
      mainBarrier()
      assertFalse(withContext(Dispatchers.Main) { controller!!.playWhenReady })
      scenario.recreate()
      mainBarrier()
      val after = withContext(Dispatchers.Main) { controller!!.playWhenReady }
      Log.i(
        "AuditAPP01",
        "beforeRecreate=false; afterRecreate=$after; mediaId=${withContext(Dispatchers.Main) {
          controller!!.currentMediaItem?.mediaId
        }}",
      )
      assertFalse("Recreating the shortcut-launched Activity replayed a paused book", after)
    } finally {
      withContext(Dispatchers.Main) { playerController.awaitConnect()?.pause() }
      scenario.close()
    }
  }

  private fun mainBarrier() {
    val latch = CountDownLatch(1)
    Handler(Looper.getMainLooper()).postDelayed({ latch.countDown() }, 1000L)
    assertTrue("Main looper did not process the observation barrier", latch.await(5, TimeUnit.SECONDS))
  }

  private fun writeWave(file: File) {
    val length = 60 * 8000 * 2
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(length + 36).put("WAVEfmt ".toByteArray())
    header.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
    header.put("data".toByteArray()).putInt(length)
    file.outputStream().use { out ->
      out.write(header.array())
      repeat(length / 1024) { out.write(ByteArray(1024)) }
      out.write(ByteArray(length % 1024))
    }
  }
}
