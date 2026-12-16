package voice.app.navigation

import android.app.Application
import android.content.Intent
import androidx.datastore.core.DataStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import voice.app.MainActivity
import voice.core.common.AppInfoProvider
import voice.core.data.BookId
import voice.navigation.Destination
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = Application::class)
class StartDestinationProviderTest {

  @Test
  fun `new install shows whats new`() = runTest {
    val result = provider(seenInstall = 0L, installStamp = 1_000L).invoke(Intent())
    assertEquals(listOf(Destination.WhatsNew), result.destinations)
    assertFalse(result.shouldPlayCurrent)
  }

  @Test
  fun `reinstall over the same version shows whats new again`() = runTest {
    val result = provider(seenInstall = 1_000L, installStamp = 2_000L).invoke(Intent())
    assertEquals(listOf(Destination.WhatsNew), result.destinations)
  }

  @Test
  fun `reopening the same install opens book overview`() = runTest {
    val result = provider(seenInstall = 2_000L, installStamp = 2_000L).invoke(Intent())
    assertEquals(listOf(Destination.BookOverview), result.destinations)
  }

  @Test
  fun `opens playback when go-to-book extra is set even if whats new is pending`() = runTest {
    val bookId = BookId("content://book")
    val provider = provider(
      currentBook = bookId,
      seenInstall = 1_000L,
      installStamp = 2_000L,
    )
    val intent = Intent().putExtra(MainActivity.NI_GO_TO_BOOK, true)
    val result = provider(intent)
    assertEquals(
      listOf(Destination.BookOverview, Destination.Playback(bookId)),
      result.destinations,
    )
    assertFalse(result.shouldPlayCurrent)
  }

  @Test
  fun `playCurrent marks playback without playing during resolution even if whats new is pending`() = runTest {
    val bookId = BookId("content://book")
    val provider = provider(
      currentBook = bookId,
      seenInstall = 1_000L,
      installStamp = 2_000L,
    )
    val intent = Intent().setAction("playCurrent")
    val result = provider(intent)
    assertEquals(
      listOf(Destination.BookOverview, Destination.Playback(bookId)),
      result.destinations,
    )
    assertTrue(result.shouldPlayCurrent)
  }

  @Test
  fun `playCurrent without a current book still shows whats new`() = runTest {
    val result = provider(seenInstall = 1_000L, installStamp = 2_000L)
      .invoke(Intent().setAction("playCurrent"))
    assertEquals(listOf(Destination.WhatsNew), result.destinations)
    assertFalse(result.shouldPlayCurrent)
  }

  private fun provider(
    currentBook: BookId? = null,
    seenInstall: Long = 0L,
    installStamp: Long = 1_000L,
  ): StartDestinationProvider {
    return StartDestinationProvider(
      currentBookStore = MemoryDataStore(currentBook),
      whatsNewSeenInstallStore = MemoryDataStore(seenInstall),
      appInfoProvider = object : AppInfoProvider {
        override val versionName: String = "5.1"
        override val installStamp: Long = installStamp
        override val analyticsIncluded: Boolean = false
        override val supportDevelopmentIncluded: Boolean = false
      },
    )
  }
}

private class MemoryDataStore<T>(initial: T) : DataStore<T> {
  private val value = MutableStateFlow(initial)
  override val data: Flow<T> get() = value
  override suspend fun updateData(transform: suspend (t: T) -> T): T {
    return value.updateAndGet { transform(it) }
  }
}
