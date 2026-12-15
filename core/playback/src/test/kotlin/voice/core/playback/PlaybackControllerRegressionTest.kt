package voice.core.playback

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.common.util.concurrent.Futures
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import voice.core.data.BookId
import voice.core.playback.session.PlaybackService
import java.io.IOException
import kotlin.test.assertSame

@RunWith(AndroidJUnit4::class)
class PlaybackControllerRegressionTest {
  private val connected = mockk<MediaController>(relaxed = true) {
    every { isConnected } returns true
  }

  @Before
  fun setUp() {
    Dispatchers.setMain(UnconfinedTestDispatcher())
    mockkConstructor(MediaController.Builder::class)
    every { anyConstructed<MediaController.Builder>().buildAsync() } returns Futures.immediateFuture(connected)
  }

  @After
  fun tearDown() {
    unmockkConstructor(MediaController.Builder::class)
    Dispatchers.resetMain()
  }

  @Test
  fun `PB06 an exceptionally completed connection is replaced by a new build`() = runTest {
    val failed = CompletableDeferred<MediaController>()
    val _ = failed.completeExceptionally(IOException("first connection rejected"))
    assertRecoveryFrom(failed)
  }

  @Test
  fun `PB06 a cancelled connection is replaced by a new build`() = runTest {
    val cancelled = CompletableDeferred<MediaController>()
    cancelled.cancel()
    assertRecoveryFrom(cancelled)
  }

  @Test
  fun `PB06 a disconnected successful connection remains a healthy recovery control`() = runTest {
    val disconnected = mockk<MediaController>(relaxed = true) {
      every { isConnected } returns false
    }
    assertRecoveryFrom(CompletableDeferred(disconnected))
    verify(exactly = 1) { disconnected.release() }
  }

  private suspend fun assertRecoveryFrom(previous: Deferred<MediaController>) {
    val subject = PlayerController(
      context = tokenContext(),
      currentBookStoreId = MemoryDataStore<BookId?>(null),
      playbackModes = MemoryDataStore(emptyMap<String, Int>()),
      contentRepo = mockk(),
      mediaItemProvider = mockk(),
      onlinePlaybackCatalog = mockk(),
    )
    // Seed only the failed attempt. Recovery must execute the production getter and new build.
    PlayerController::class.java.getDeclaredField("_controller").apply { isAccessible = true }.set(subject, previous)

    assertSame(connected, subject.awaitConnect(), "the same PlayerController must recover without rebuilding the application")
    assertSame(connected, subject.awaitConnect(), "the recovered connection should then be reused")
    verify(exactly = 1) { anyConstructed<MediaController.Builder>().buildAsync() }
  }

  private fun tokenContext(): Context {
    val packageName = "voice.core.playback.pb06"
    val service = ServiceInfo().apply {
      this.packageName = packageName
      name = PlaybackService::class.java.name
    }
    val manager = mockk<PackageManager> {
      every { getApplicationInfo(packageName, any<Int>()) } returns ApplicationInfo().apply { uid = 10_001 }
      every { queryIntentServices(any<Intent>(), any<Int>()) } returns listOf(ResolveInfo().apply { serviceInfo = service })
    }
    val context = mockk<Context>(relaxed = true)
    every { context.packageName } returns packageName
    every { context.packageManager } returns manager
    every { context.applicationContext } returns context
    return context
  }
}
