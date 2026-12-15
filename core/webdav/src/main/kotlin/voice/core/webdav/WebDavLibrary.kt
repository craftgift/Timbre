package voice.core.webdav

import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import voice.core.common.RemoteLibraryMutationGate
import voice.core.data.BookId
import voice.core.data.normalizeRemoteUrl
import voice.core.data.repo.RemoteLibraryMutationCoordinator
import voice.core.data.repo.RemoteUrlMigration
import voice.core.data.repo.RemoteUrlMigrationIntent
import voice.core.data.store.CurrentBookStore
import java.util.UUID

/**
 * Facade for the server management and remote browsing ui.
 */
@SingleIn(AppScope::class)
@Inject
@ContributesBinding(AppScope::class)
public class WebDavLibrary internal constructor(
  @WebDavServersStore private val serversStore: DataStore<List<WebDavServer>>,
  @WebDavBookSourcesStore private val sourcesStore: DataStore<List<WebDavBookSource>>,
  private val secrets: WebDavSecrets,
  private val client: WebDavClient,
  private val resolver: WebDavCredentialResolver,
  private val remoteUrlMigration: RemoteUrlMigration,
  @CurrentBookStore private val currentBookStore: DataStore<BookId?>,
  private val mutationGate: RemoteLibraryMutationGate,
) : RemoteLibraryMutationCoordinator {

  public suspend fun recoverPendingMigrations() {
    mutationGate.withLock { drainPendingMigrationsLocked() }
  }

  /** Runs local writes against one address snapshot after forward recovery. */
  public override suspend fun <T> withStableLibrary(block: suspend () -> T): T = mutationGate.withLock {
    drainPendingMigrationsLocked()
    block()
  }

  public fun servers(): Flow<List<WebDavServer>> {
    return serversStore.data
  }

  /** Persisted mappings, including legacy SingleBook directories and audio-file entries. */
  public fun bookSources(): Flow<List<WebDavBookSource>> {
    return sourcesStore.data
  }

  public suspend fun server(serverId: String): WebDavServer? {
    return serversStore.data.first().firstOrNull { it.id == serverId }
  }

  /**
   * Creates or updates a server. [password] of null or blank keeps the stored
   * password of an existing server.
   */
  public suspend fun saveServer(
    name: String,
    baseUrl: String,
    username: String,
    password: String?,
    trustAllCertificates: Boolean,
    existingId: String? = null,
  ) {
    mutationGate.withLock {
      val normalized = normalizeBaseUrl(baseUrl)
      val id = existingId ?: UUID.randomUUID().toString()
      drainPendingMigrationsLocked(id)
      val existing = server(id)
      val oldPrefix = existing?.baseUrl
      val addressChanged = oldPrefix?.trim()?.trimEnd('/') != normalized
      if (addressChanged) {
        requireUnsharedPrefixesLocked(id, listOfNotNull(oldPrefix, normalized))
      }
      val encryptedPassword = if (password.isNullOrBlank()) {
        existing?.encryptedPassword
          ?: throw IllegalArgumentException("A password is required for a new server")
      } else {
        secrets.encrypt(password)
      }
      val target = WebDavServer(
        id = id,
        name = name.ifBlank { normalized },
        baseUrl = normalized,
        username = username,
        encryptedPassword = encryptedPassword,
        trustAllCertificates = trustAllCertificates,
      )
      if (oldPrefix != null && addressChanged) {
        val intent = RemoteUrlMigrationIntent(
          opId = UUID.randomUUID().toString(),
          ownerId = id,
          oldPrefix = oldPrefix,
          newPrefix = normalized,
          opaqueTargetConfig = Json.encodeToString(WebDavServer.serializer(), target),
        )
        remoteUrlMigration.commit(intent)
        completeMigrationLocked(intent)
      } else {
        publishServerLocked(target)
      }
    }
  }

  /** Removes the server and all book registrations that point into it. */
  public suspend fun deleteServer(id: String) {
    mutationGate.withLock<Unit> {
      drainPendingMigrationsLocked(id)
      val removed = server(id)
      // Keep the server available for a retry if either write is interrupted.
      sourcesStore.updateData { sources -> sources.filterNot { it.serverId == id } }
      serversStore.updateData { servers -> servers.filterNot { it.id == id } }
      resolver.invalidate()
      if (removed != null) {
        client.invalidateListingsForServer(removed)
      } else {
        client.invalidateListingsForServer(id)
      }
    }
  }

  private suspend fun drainPendingMigrationsLocked(ownerId: String? = null) {
    for (intent in remoteUrlMigration.pending(ownerId)) {
      completeMigrationLocked(intent)
    }
  }

  private suspend fun requireUnsharedPrefixesLocked(
    ownerId: String,
    prefixes: List<String>,
  ) {
    val otherRoots = serversStore.data.first().filterNot { it.id == ownerId }.map { it.baseUrl }
    val otherPendingRoots = remoteUrlMigration.pending().filterNot { it.ownerId == ownerId }
      .flatMap { listOf(it.oldPrefix, it.newPrefix) }
    val protectedRoots = (otherRoots + otherPendingRoots).map { it.trim().trimEnd('/') }
    require(
      prefixes.none { prefix ->
        val normalized = prefix.trim().trimEnd('/')
        protectedRoots.any { other -> normalized.belongsToPrefix(other) || other.belongsToPrefix(normalized) }
      },
    ) { "WebDAV address overlaps another server or a pending migration" }
  }

  private suspend fun completeMigrationLocked(intent: RemoteUrlMigrationIntent) {
    val target = runCatching {
      Json.decodeFromString(WebDavServer.serializer(), intent.opaqueTargetConfig)
    }.getOrElse { throw IllegalStateException("Saved WebDAV migration target is invalid") }
    check(target.id == intent.ownerId && target.baseUrl == intent.newPrefix) {
      "Saved WebDAV migration target does not match its owner and prefix"
    }
    val existing = checkNotNull(server(intent.ownerId)) {
      "Cannot recover WebDAV migration because its server no longer exists"
    }
    check(existing.baseUrl == intent.oldPrefix || existing == target) {
      "Cannot recover WebDAV migration over a different server configuration"
    }
    remoteUrlMigration.resume(intent)
    rewriteRegisteredSources(intent.ownerId, intent.oldPrefix, intent.newPrefix)
    currentBookStore.updateData { current ->
      current?.let { BookId(rewriteUrlPrefix(it.value, intent.oldPrefix, intent.newPrefix)) }
    }
    publishServerLocked(target)
    remoteUrlMigration.acknowledge(intent)
  }

  private suspend fun publishServerLocked(server: WebDavServer) {
    serversStore.updateData { servers -> servers.filterNot { it.id == server.id } + server }
    resolver.invalidate()
    client.invalidateListingsForServer(server)
  }

  public suspend fun testConnection(
    baseUrl: String,
    username: String,
    password: String,
    trustAllCertificates: Boolean,
  ): WebDavProbeResult {
    val normalized = normalizeBaseUrl(baseUrl)
    val probeServer = WebDavServer(
      id = "probe",
      name = "probe",
      baseUrl = normalized,
      username = username,
      encryptedPassword = "",
      trustAllCertificates = trustAllCertificates,
    )
    return client.probe(probeServer, password, normalized)
  }

  public suspend fun testConnectionWithSavedPassword(
    serverId: String,
    baseUrl: String,
    username: String,
    trustAllCertificates: Boolean,
  ): WebDavProbeResult {
    val password = withContext(Dispatchers.IO) {
      server(serverId)?.let { secrets.decrypt(it.encryptedPassword) }
    } ?: return WebDavProbeResult.AuthError
    return testConnection(baseUrl, username, password, trustAllCertificates)
  }

  /** Servers whose password needs to be re-entered (see [WebDavCredentialResolver.undecryptableServerIds]). */
  public fun undecryptableServerIds(): Set<String> = resolver.undecryptableServerIds()

  public suspend fun list(
    serverId: String,
    url: String,
    refresh: Boolean = false,
  ): List<WebDavResource> {
    val resolved = resolver.byId(serverId) ?: throw WebDavException.Auth(url)
    return client.list(resolved.server, resolved.password, url, refresh)
  }

  /** Stores a directory mapping without listing children or registering scanner books. */
  public suspend fun mapFolder(
    serverId: String,
    url: String,
    displayName: String,
  ) {
    mutationGate.withLock<Unit> {
      drainPendingMigrationsLocked(serverId)
      val normalizedUrl = requireCurrentServerUrlLocked(serverId, url)
      sourcesStore.updateData { sources ->
        val existing = sources.firstOrNull {
          it.serverId == serverId && normalizeRemoteUrl(it.url) == normalizedUrl
        }
        val mapping = existing?.copy(url = normalizedUrl, displayName = displayName, isDirectory = true)
          ?: WebDavBookSource(serverId, normalizedUrl, displayName, WebDavBookSource.Mode.LibraryRoot, isDirectory = true)
        sources.filterNot { it.serverId == serverId && normalizeRemoteUrl(it.url) == normalizedUrl } + mapping
      }
    }
  }

  public suspend fun removeBookSource(source: WebDavBookSource) {
    mutationGate.withLock<Unit> {
      drainPendingMigrationsLocked(source.serverId)
      // Older releases could leave a mapping behind after deleting its server.
      val url = normalizeRemoteUrl(source.url)
      server(source.serverId)?.let { current ->
        require(url.belongsToPrefix(current.baseUrl)) { "WebDAV source does not belong to the current server address" }
      }
      sourcesStore.updateData { sources ->
        sources.filterNot { it.serverId == source.serverId && normalizeRemoteUrl(it.url) == url && it.mode == source.mode }
      }
    }
  }

  private suspend fun requireCurrentServerUrlLocked(
    serverId: String,
    url: String,
  ): String {
    val current = requireNotNull(server(serverId)) { "WebDAV server no longer exists" }
    val normalized = normalizeRemoteUrl(url)
    require(normalized.belongsToPrefix(current.baseUrl)) { "WebDAV source does not belong to the current server address" }
    return normalized
  }

  private suspend fun rewriteRegisteredSources(
    serverId: String,
    oldPrefix: String,
    newPrefix: String,
  ) {
    sourcesStore.updateData { sources ->
      sources.map { source ->
        if (source.serverId != serverId || !source.url.belongsToPrefix(oldPrefix)) {
          source
        } else {
          source.copy(
            url = rewriteUrlPrefix(source.url, oldPrefix, newPrefix),
            lastExpandedUrls = source.lastExpandedUrls.map { rewriteUrlPrefix(it, oldPrefix, newPrefix) },
            excludedUrls = source.excludedUrls.map { rewriteUrlPrefix(it, oldPrefix, newPrefix) },
          )
        }
      }
    }
  }

  public companion object {

    public fun normalizeBaseUrl(baseUrl: String): String {
      val trimmed = baseUrl.trim().trimEnd('/')
      if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
        throw IllegalArgumentException("WebDAV address must start with http:// or https://")
      }
      return trimmed
    }
  }
}

private fun rewriteUrlPrefix(
  value: String,
  oldPrefix: String,
  newPrefix: String,
): String {
  val old = oldPrefix.trimEnd('/')
  val new = newPrefix.trimEnd('/')
  return when {
    value == old -> new
    value.startsWith("$old/") -> new + value.removePrefix(old)
    else -> value
  }
}

private fun String.belongsToPrefix(prefix: String): Boolean {
  val old = prefix.trimEnd('/')
  return this == old || startsWith("$old/")
}
