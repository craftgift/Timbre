package voice.core.cloudDrive

import androidx.datastore.core.DataStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class CloudDriveRefreshRegressionTest {
  private val provider = CountingProvider()
  private val store = MemoryStore()
  private val library = CloudDriveLibrary(setOf(provider), store, PlainSecrets)
  private val folder = CloudDriveEntry("mapped", "Validation", true)

  @Test
  fun logoutAndSwitchNeverServeAnOldListing() = runBlocking<Unit> {
    val account = library.login("quark", "first")
    provider.entries = listOf(folder)
    assertEquals(listOf(folder), library.browse(account.id, "0"))
    assertEquals(listOf(folder), library.browse(account.id, "0"))
    assertEquals(1, provider.listCalls.get())
    library.logout(account.id)
    assertFailsWith<CloudDriveAuthenticationException> { library.browse(account.id, "0") }
    val _ = library.login("quark", "first")
    provider.entries = emptyList()
    assertEquals(emptyList(), library.browse(account.id, "0"))
    provider.accountId = "second"
    val _ = library.login("quark", "second")
    assertFailsWith<CloudDriveAuthenticationException> { library.browse(account.id, "0") }
    assertEquals(2, provider.listCalls.get())
  }

  @Test
  fun aDelayedResponseCannotRepopulateMetadataAfterReloginWithIdenticalCredentials() = runBlocking<Unit> {
    val account = library.login("quark", "same")
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    provider.entries = listOf(folder)
    provider.beforeList = {
      started.complete(Unit)
      release.await()
    }
    val request = async { assertFailsWith<CloudDriveAuthenticationException> { library.browse(account.id, "0") } }
    try {
      withTimeout(5_000) {
        started.await()
        library.logout(account.id)
        val _ = library.login("quark", "same")
      }
    } finally {
      release.complete(Unit)
    }
    val _ = request.await()
    assertTrue(store.data.value.entries.isEmpty())
    assertTrue(store.data.value.folderChildren.isEmpty())
    provider.entries = emptyList()
    assertEquals(emptyList(), library.browse(account.id, "0"))
    assertEquals(2, provider.listCalls.get())
  }

  @Test
  fun concurrentSearchesShareSuccessfulRefreshesAndLimitRequests() = runBlocking<Unit> {
    val account = library.login("quark", "first")
    repeat(12) { library.mapFolder(account.id, folder.copy(id = it.toString())) }
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val active = AtomicInteger()
    val peak = AtomicInteger()
    provider.beforeList = {
      val current = active.incrementAndGet()
      peak.updateAndGet { maxOf(it, current) }
      if (current == 4) started.complete(Unit)
      release.await()
      active.decrementAndGet()
    }
    val first = async { library.refreshMappedFolders() }
    val second = async { library.refreshMappedFolders() }
    try {
      withTimeout(5_000) { started.await() }
    } finally {
      release.complete(Unit)
    }
    first.await()
    second.await()
    assertEquals(4, peak.get())
    assertEquals(12, provider.listCalls.get())
  }

  @Test
  fun listingCacheExpiresAndEvictsLeastRecentlyUsedFoldersByTotalEntryCount() {
    var now = 0L
    val cache = FolderListingCache(maxEntries = 2) { now }
    val first = "quark:a" to "1"
    val second = "quark:a" to "2"
    val third = "quark:a" to "3"
    cache.put(first, listOf(folder))
    cache.put(second, listOf(folder))
    assertEquals(listOf(folder), cache.get(first))
    cache.put(third, listOf(folder))
    assertNull(cache.get(second))
    cache.put(third, List(3) { folder })
    assertNull(cache.get(third))
    assertEquals(listOf(folder), cache.get(first))
    now = 60_000_000_000L
    assertNull(cache.get(first))
  }

  @Test
  fun successfulEmptyFolderRefreshHonorsThrottle() = runBlocking<Unit> {
    assertSuccessfulRefreshIsThrottled(emptyList())
  }

  @Test
  fun successfulAudioOnlyFolderRefreshHonorsThrottle() = runBlocking<Unit> {
    assertSuccessfulRefreshIsThrottled(listOf(CloudDriveEntry("audio", "01.mp3", false)))
  }

  @Test
  fun failedRefreshDoesNotThrottleTheNextRecoveryAttempt() = runBlocking<Unit> {
    val account = library.login("quark", "validation-only")
    library.mapFolder(account.id, folder)
    provider.failNext.set(true)

    library.refreshMappedFolders()
    library.refreshMappedFolders()

    assertEquals(2, provider.listCalls.get())
  }

  private suspend fun assertSuccessfulRefreshIsThrottled(entries: List<CloudDriveEntry>) {
    provider.entries = entries
    val account = library.login("quark", "validation-only")
    library.mapFolder(account.id, folder)

    library.refreshMappedFolders()
    library.refreshMappedFolders()

    assertEquals(1, provider.listCalls.get(), "A successful listing without subdirectories must still arm the refresh TTL")
    library.refreshMappedFolders(force = true)
    assertEquals(2, provider.listCalls.get())
  }

  private class CountingProvider : CloudDriveProvider {
    override val id = "quark"
    override val loginUrl = "https://pan.quark.cn/"
    override val userAgent = "validation"
    val listCalls = AtomicInteger()
    val failNext = AtomicBoolean()
    var entries = emptyList<CloudDriveEntry>()
    var accountId = "validation"
    var beforeList: suspend () -> Unit = {}
    override suspend fun login(cookie: String) = CloudDriveLoginResult(accountId, "Validation", cookie)
    override suspend fun list(
      cookie: String,
      folderId: String,
    ): CloudDriveListing {
      listCalls.incrementAndGet()
      beforeList()
      if (failNext.getAndSet(false)) throw CloudDriveRequestException("Controlled listing failure", true)
      return CloudDriveListing(entries)
    }
    override suspend fun resolve(
      cookie: String,
      fileId: String,
    ): CloudDriveStream = error("Playback is not part of this test")
  }

  private class MemoryStore : DataStore<CloudDriveState> {
    private val mutex = Mutex()
    private val value = MutableStateFlow(CloudDriveState())
    override val data = value
    override suspend fun updateData(transform: suspend (CloudDriveState) -> CloudDriveState): CloudDriveState = mutex.withLock {
      transform(value.value).also { value.value = it }
    }
  }

  private object PlainSecrets : CloudDriveSecrets {
    override fun encrypt(value: String) = "encrypted:$value"
    override fun decrypt(value: String) = value.removePrefix("encrypted:")
  }
}
