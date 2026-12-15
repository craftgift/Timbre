package voice.core.webdav

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import voice.core.common.RemoteLibraryMutationGate
import voice.core.data.BookId
import voice.core.data.repo.RemoteUrlMigration
import voice.core.data.repo.RemoteUrlMigrationIntent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class WebDavSourceRegressionTest {
  private lateinit var fixture: WebDavRegressionFixture

  @Before
  fun setUp() {
    fixture = WebDavRegressionFixture(ApplicationProvider.getApplicationContext<Application>())
  }

  @After
  fun tearDown() {
    fixture.close()
  }

  @Test
  fun serverReadFailureRetriesWithoutCrashingBackgroundCollector() = runTest {
    var attempts = 0
    val store = object : androidx.datastore.core.DataStore<List<WebDavServer>> by fixture.servers {
      override val data = kotlinx.coroutines.flow.flow<List<WebDavServer>> {
        attempts++
        if (attempts == 1) throw java.io.IOException("temporary read failure")
        emit(listOf(fixture.config))
      }
    }
    val _ = WebDavCredentialResolver(store, fixture.secrets, backgroundScope)
    testScheduler.runCurrent()
    assertEquals(1, attempts)
    testScheduler.advanceTimeBy(1_001)
    assertEquals(2, attempts)
  }

  @Test
  fun wdT03UndecryptableServerMappingDoesNotRequireScannerAuthentication() = runTest {
    val remembered = listOf("${fixture.config.baseUrl}/book/")
    val source = root(remembered)
    val sources = MemoryDataStore(listOf(source))
    val credentialsScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val unavailableSecrets = object : WebDavSecrets {
      override fun encrypt(plain: String): String = error("Not used")
      override fun decrypt(encrypted: String): String? = null
    }
    val resolver = WebDavCredentialResolver(fixture.servers, unavailableSecrets, credentialsScope)
    try {
      assertTrue(fixture.config.id in resolver.undecryptableServerIds())
      val provider = WebDavRemoteBookSources(sources)
      assertEquals(emptyList(), provider.books().first())
      assertTrue(provider.hasAnyBooks())
      assertEquals(remembered, sources.data.first().single().lastExpandedUrls)
      assertEquals(0, fixture.server.requestCount)
    } finally {
      credentialsScope.cancel()
    }
  }

  @Test
  fun wdT04ScannerLeavesLegacyExpansionUntouchedWithoutRequestingIt() = runTest {
    val remembered = listOf("${fixture.config.baseUrl}/book/")
    val sources = MemoryDataStore(listOf(root(remembered)))
    fixture.server.enqueue(regressionDavSelfFailure("/dav/"))
    val provider = WebDavRemoteBookSources(sources)
    val books = provider.books().first()
    assertEquals(emptyList(), books)
    assertEquals(0, fixture.server.requestCount)
    assertEquals(remembered, sources.data.first().single().lastExpandedUrls)
  }

  @Test
  fun wdT07ChangingServerAddressKeepsRemovedBooksExcluded() = runTest {
    val oldBase = fixture.config.baseUrl
    val newBase = fixture.server.url("/moved-dav").toString()
    val sources = MemoryDataStore(
      listOf(root(listOf("$oldBase/kept/")).copy(excludedUrls = listOf("$oldBase/removed"))),
    )
    val migratedPrefixes = mutableListOf<Pair<String, String>>()
    val migration = object : RemoteUrlMigration {
      private val intents = mutableListOf<RemoteUrlMigrationIntent>()
      override suspend fun pending(ownerId: String?): List<RemoteUrlMigrationIntent> =
        intents.filter { ownerId == null || it.ownerId == ownerId }
      override suspend fun commit(intent: RemoteUrlMigrationIntent) {
        check(intents.none { it.ownerId == intent.ownerId })
        migrate(intent.oldPrefix, intent.newPrefix)
        intents += intent
      }
      override suspend fun resume(intent: RemoteUrlMigrationIntent) {
        check(intent in intents)
      }
      override suspend fun acknowledge(intent: RemoteUrlMigrationIntent) {
        check(intents.remove(intent))
      }
      override suspend fun migrate(
        oldPrefix: String,
        newPrefix: String,
      ) {
        migratedPrefixes += oldPrefix to newPrefix
      }
    }
    val library = WebDavLibrary(
      serversStore = fixture.servers,
      sourcesStore = sources,
      secrets = fixture.secrets,
      client = fixture.client,
      resolver = fixture.resolver,
      remoteUrlMigration = migration,
      currentBookStore = MemoryDataStore<BookId?>(BookId("$oldBase/kept")),
      mutationGate = RemoteLibraryMutationGate(),
    )
    library.saveServer(
      name = fixture.config.name,
      baseUrl = newBase,
      username = fixture.config.username,
      password = null,
      trustAllCertificates = false,
      existingId = fixture.config.id,
    )
    assertEquals(listOf(oldBase to newBase), migratedPrefixes)
    fixture.server.enqueue(regressionDavListing("/moved-dav/", "/moved-dav/removed/", "/moved-dav/kept/"))
    val books = WebDavRemoteBookSources(sources).books().first()
    assertEquals(emptyList(), books)
    assertEquals(newBase, sources.data.first().single().url)
    assertEquals(listOf("$newBase/kept/"), sources.data.first().single().lastExpandedUrls)
    assertEquals(0, fixture.server.requestCount)
    assertEquals(listOf("$newBase/removed"), sources.data.first().single().excludedUrls)
  }

  private fun root(remembered: List<String>): WebDavBookSource = WebDavBookSource(
    serverId = fixture.config.id,
    url = fixture.config.baseUrl,
    displayName = "Regression Library",
    mode = WebDavBookSource.Mode.LibraryRoot,
    lastExpandedUrls = remembered,
  )
}
