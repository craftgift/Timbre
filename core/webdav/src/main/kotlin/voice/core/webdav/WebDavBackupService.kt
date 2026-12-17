package voice.core.webdav

import android.net.Uri
import android.os.Build
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import androidx.datastore.core.DataStore
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import voice.core.data.Book
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.backup.BackupBookBlocker
import voice.core.data.backup.BackupBookMountFilter
import voice.core.data.backup.BackupBookOrigin
import voice.core.data.backup.BackupBookOriginResolver
import voice.core.data.backup.BackupBookOriginState
import voice.core.data.backup.BackupBookPreparer
import voice.core.data.backup.BackupBookSelection
import voice.core.data.backup.BookImportState
import voice.core.data.backup.ShelfBackupBook
import voice.core.data.backup.ShelfBackupContributor
import voice.core.data.backup.ShelfBackupFolderConflict
import voice.core.data.backup.ShelfBackupKind
import voice.core.data.backup.ShelfBackupRestore
import voice.core.data.backup.ShelfBackupRestoredBook
import voice.core.data.normalizeRemoteUrl
import voice.core.data.repo.BookRepository
import voice.core.data.repo.ChapterRepo
import voice.core.logging.api.Logger
import java.security.MessageDigest
import java.text.Collator
import java.time.Instant
import java.util.UUID

/**
 * Uploads the shelf ("which books, how far in") and the app settings to a
 * WebDAV folder and pulls them back.
 *
 * Local and WebDAV books are read from [BookRepository] and only merged into
 * books that already exist on this device: a book's chapters come from a local
 * folder or a WebDAV source, so restoring does not recreate them. A book that
 * is missing is counted in [WebDavRestoreResult.Success.total] but not in
 * [WebDavRestoreResult.Success.restored].
 *
 * Sections outside the book table (books from an online source, bookmarks,
 * settings) are delegated to the injected [ShelfBackupContributor]s.
 *
 * A [WebDavBackupScope] limits a backup or a restore to some books, to the
 * settings, or to both. A backup only runs once the user picked a folder, and
 * never writes an empty or half-indexed shelf over a previous backup: both
 * would silently destroy it.
 */
@SingleIn(AppScope::class)
@Inject
public class WebDavBackupService(
  private val client: WebDavClient,
  private val resolver: WebDavCredentialResolver,
  private val bookRepository: BookRepository,
  private val chapterRepo: ChapterRepo,
  private val importState: BookImportState,
  @WebDavServersStore private val serversStore: DataStore<List<WebDavServer>>,
  @WebDavBackupTargetStore private val targetStore: DataStore<WebDavBackupTarget>,
  private val contributors: Set<@JvmSuppressWildcards ShelfBackupContributor>,
  private val originResolvers: Set<@JvmSuppressWildcards BackupBookOriginResolver>,
  private val mountFilters: Set<@JvmSuppressWildcards BackupBookMountFilter>,
  private val preparers: Set<@JvmSuppressWildcards BackupBookPreparer>,
) {

  private val operationMutex = Mutex()

  private val json: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
  }

  /** The folder backups are read from and written to, null until one is picked. */
  public fun location(): Flow<WebDavBackupLocation?> {
    return combine(targetStore.data, serversStore.data) { target, servers ->
      locationOf(target, servers)
    }
  }

  /** Reads the location once, for callers that are not collecting a flow. */
  public suspend fun currentLocation(): WebDavBackupLocation? {
    return locationOf(targetStore.data.first(), serversStore.data.first())
  }

  /** Points the backup at [folderUrl] on [serverId]; both backup and restore follow it. */
  public suspend fun setLocation(
    serverId: String,
    folderUrl: String,
  ) {
    targetStore.updateData { current ->
      current.copy(serverId = serverId, folderUrl = folderUrl.trimEnd('/'))
    }
  }

  /** Remembers [label] so the next backup dialog can offer it again. */
  public suspend fun rememberLabel(label: String?) {
    targetStore.updateData { current -> current.copy(label = WebDavBackup.normalizedLabel(label)) }
  }

  /** The label of the last backup that was written, offered again next time. */
  public suspend fun lastLabel(): String? {
    return targetStore.data.first().label
  }

  /** Whether a backup can run at all: a server plus a folder the user picked. */
  public suspend fun targetStatus(): WebDavBackupTargetStatus {
    return when (resolveTarget()) {
      is Target.Ready -> WebDavBackupTargetStatus.Ready
      Target.NoServer -> WebDavBackupTargetStatus.NoServer
      Target.NoFolder -> WebDavBackupTargetStatus.NoFolder
    }
  }

  /**
   * Books a backup taken right now would miss: their import is still running
   * (only the first batch of chapters is stored) or their stored chapters are
   * incomplete.
   */
  private suspend fun pendingImports(
    books: List<Book>,
    selection: BackupBookSelection,
  ): Int {
    val importing = unfinishedImports(
      stored = books.associate { it.id to it.content.chapters.size },
      pending = importState.chapterTotals().filterKeys { selection.includes(it.value) },
    )
    if (importing > 0) return importing
    // an incomplete book is missing from all(), so it can only be told apart
    // when every book is part of the backup
    return if (selection == BackupBookSelection.All) bookRepository.incompleteCount() else 0
  }

  /** The books on this device a backup can hold, online books included, by name. */
  public suspend fun localBooks(): List<ShelfBackupBook> = withContext(Dispatchers.IO) {
    val local = mountedBooks().map { book ->
      ShelfBackupBook(id = book.id.value, name = book.content.name, author = book.content.author)
    }
    val extra = bookContributors().flatMap { contributor ->
      try {
        contributor.books()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not list the books of section ${contributor.id}")
        emptyList()
      }
    }
    (local + extra).distinctBy { it.id }.sortedWith(compareBy(Collator.getInstance()) { it.name })
  }

  /**
   * The shelf books whose source is still mounted here.
   *
   * Removing a WebDAV or cloud drive folder only drops the shelf shortcut, so
   * its book records stay active and would otherwise keep showing up in every
   * backup. A filter that does not own an id leaves it alone, which keeps local
   * books untouched.
   */
  private suspend fun mountedBooks(): List<Book> {
    val all = bookRepository.all()
    if (all.isEmpty() || mountFilters.isEmpty()) return all
    val states = mountedStates(all.map { it.id.value })
    return all.filter { book -> states[book.id.value] != false }
  }

  /**
   * The mount state each filter reports, ignoring a filter that fails.
   *
   * A store read can throw; dropping the whole backup because one module could
   * not answer would be worse than keeping its books, so a failing filter
   * simply does not vote.
   */
  private suspend fun mountedStates(bookIds: List<String>): Map<String, Boolean> {
    if (mountFilters.isEmpty() || bookIds.isEmpty()) return emptyMap()
    return mountFilters.flatMap { filter ->
      try {
        filter.mountState(bookIds).entries
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "A backup mount filter failed, keeping its books")
        emptyList()
      }
    }.associate { it.key to it.value }
  }

  /**
   * Where each of [bookIds] came from, for a list that has to name the source.
   *
   * Ids no module claims are absent, which is how a local book stays unlabelled.
   */
  public suspend fun origins(bookIds: List<String>): Map<String, BackupBookOrigin> {
    return resolvedOrigins(bookIds).mapValues { it.value.origin }
  }

  /**
   * What each module knows about the given ids, ignoring a module that fails.
   *
   * A store read can throw; letting one module take the whole analysis down
   * would hide the state of every other book, so a failing resolver simply
   * does not answer.
   */
  private suspend fun resolvedOrigins(bookIds: List<String>): Map<String, BackupBookOriginState> {
    if (bookIds.isEmpty() || originResolvers.isEmpty()) return emptyMap()
    return originResolvers.flatMap { resolver ->
      try {
        resolver.resolve(bookIds).entries
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "A backup origin resolver failed, leaving its books unlabelled")
        emptyList()
      }
    }.associate { it.key to it.value }
  }

  /**
   * Writes [scope] of the shelf to the backup file of [label]; a null or blank
   * label is the unnamed default backup.
   *
   * This overload binds no destination and asks for no overwrite confirmation,
   * so it must not be used by UI code: prefer the four-argument overload that
   * takes the location the user actually confirmed.
   */
  @VisibleForTesting
  internal suspend fun backup(
    label: String? = null,
    scope: WebDavBackupScope = WebDavBackupScope.Everything,
  ): WebDavBackupResult {
    when (resolveTarget()) {
      is Target.Ready -> Unit
      Target.NoServer -> return WebDavBackupResult.NoServer
      Target.NoFolder -> return WebDavBackupResult.NoFolder
    }
    return when (val prepared = prepare(scope)) {
      is WebDavBackupDraftResult.Ready -> upload(prepared.draft, label)
      WebDavBackupDraftResult.EmptyShelf -> WebDavBackupResult.EmptyShelf
      is WebDavBackupDraftResult.BooksLoading -> WebDavBackupResult.BooksLoading(prepared.count)
      is WebDavBackupDraftResult.Failure -> WebDavBackupResult.Failure(prepared.reason)
    }
  }

  /** Prepares and writes a manual backup only to the folder shown in the confirmation UI. */
  public suspend fun backup(
    label: String?,
    scope: WebDavBackupScope,
    expectedLocation: WebDavBackupLocation,
    overwriteConfirmed: Boolean,
  ): WebDavBackupResult = operationMutex.withLock {
    withContext(Dispatchers.IO) {
      val initial = when (val target = resolveTarget()) {
        is Target.Ready -> target
        Target.NoServer -> return@withContext WebDavBackupResult.NoServer
        Target.NoFolder -> return@withContext WebDavBackupResult.NoFolder
      }
      if (initial.location != expectedLocation) return@withContext changedDestination()
      when (val prepared = prepare(scope)) {
        is WebDavBackupDraftResult.Ready -> uploadLocked(
          draft = prepared.draft,
          label = label,
          protectForeign = false,
          expectedLocation = expectedLocation,
          expectedFileName = WebDavBackup.fileName(label),
          beforeCommit = null,
          overwriteCondition = if (overwriteConfirmed) {
            WebDavWriteCondition.Unconditional
          } else {
            WebDavWriteCondition.Missing
          },
        )
        WebDavBackupDraftResult.EmptyShelf -> WebDavBackupResult.EmptyShelf
        is WebDavBackupDraftResult.BooksLoading -> WebDavBackupResult.BooksLoading(prepared.count)
        is WebDavBackupDraftResult.Failure -> WebDavBackupResult.Failure(prepared.reason)
      }
    }
  }

  /**
   * Builds the backup of [scope] without uploading it. The draft carries a
   * fingerprint of its content, so the automatic backup can skip an upload
   * when nothing changed since the last one.
   */
  public suspend fun prepare(
    scope: WebDavBackupScope = WebDavBackupScope.Everything,
    automatic: Boolean = false,
  ): WebDavBackupDraftResult = withContext(Dispatchers.IO) {
    try {
      buildDraft(scope, automatic)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w(e, "Could not build the backup")
      WebDavBackupDraftResult.Failure(e.describe())
    }
  }

  private suspend fun buildDraft(
    scope: WebDavBackupScope,
    automatic: Boolean,
  ): WebDavBackupDraftResult {
    if (scope.isEmpty) return WebDavBackupDraftResult.EmptyShelf
    val selection = effectiveSelection(scope)
    val all = if (selection == null) emptyList() else mountedBooks()
    val books = all.filter { selection?.includes(it.id.value) == true }.sortedBy { it.id.value }
    val scopedBookIds = if (selection == null) {
      emptySet()
    } else {
      val ids = all.mapTo(mutableSetOf()) { it.id.value }
      for (contributor in bookContributors()) {
        try {
          ids += contributor.books().map { it.id }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Logger.w(e, "WebDAV backup could not list books from section ${contributor.id}")
          return WebDavBackupDraftResult.Failure("${contributor.id}: ${e.describe()}")
        }
      }
      ids.filterTo(mutableSetOf()) { selection.includes(it) }
    }
    val extras = linkedMapOf<String, JsonElement>()
    var extraBookCount = 0
    var settingsCount = 0
    var preservesEmptyBookScope = false
    for (contributor in contributors.sortedBy { it.id }) {
      val contributorSelection = selectionFor(contributor, scope) ?: continue
      // Never overwrite a complete backup with a silently incomplete section.
      val contribution = try {
        contributor.save(contributorSelection, scopedBookIds)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "WebDAV backup could not read section ${contributor.id}")
        return WebDavBackupDraftResult.Failure("${contributor.id}: ${e.describe()}")
      }
      if (contribution.count == 0) continue
      extras[contributor.id] = contribution.payload
      if (contributor.kind == ShelfBackupKind.Books && contributor.preservesEmptyBookScope) {
        preservesEmptyBookScope = true
      }
      when {
        contributor.kind == ShelfBackupKind.Settings -> settingsCount += contribution.count
        contribution.countsAsBook -> extraBookCount += contribution.count
      }
    }
    // books whose chapters are not stored yet are skipped by all(): a backup
    // taken now could never be restored, so wait for the index instead
    if (selection != null) {
      val pending = pendingImports(all, selection)
      if (pending > 0) return WebDavBackupDraftResult.BooksLoading(pending)
    }
    val bookCount = books.size + extraBookCount
    // checked after the contributors ran: online books alone are a shelf too.
    // A backup that should hold books but holds none would overwrite a usable
    // backup with nothing
    val empty = if (selection != null) bookCount == 0 && !preservesEmptyBookScope else settingsCount == 0
    if (empty) return WebDavBackupDraftResult.EmptyShelf

    if (selection is BackupBookSelection.Only) {
      val savedIds = books.map { it.id.value }.toSet() + extraBooks(
        WebDavBackup(createdAt = "", books = emptyList(), extras = extras),
      ).map { it.id }
      val missing = selection.ids - savedIds
      if (missing.isNotEmpty()) {
        // A manual backup is a deliberate choice, so an unavailable book is an error the
        // user has to see. An automatic backup reuses a persisted list: after the user
        // deletes a selected book every run would fail forever with no way to recover,
        // so the vanished ids are dropped instead. An all-gone selection stays an error.
        if (!automatic || missing.size == selection.ids.size) {
          return WebDavBackupDraftResult.Failure(
            "Some selected books are unavailable. Select the books again.",
            cause = WebDavFailureCause.BooksUnavailable,
          )
        }
        Logger.d("Automatic WebDAV backup skips ${missing.size} book(s) that are no longer on the shelf")
      }
    }
    val destination = targetStore.data.first()
    val deviceId = deviceId()
    val draft = buildPayload(
      books = books,
      extras = extras,
      automatic = automatic,
      deviceId = deviceId,
      target = destination,
      bookCount = bookCount,
      settingsCount = settingsCount,
    )
    if (draft != null) return draft

    // The payload is too large to write. Retry once without the embedded images so
    // the backup still lands: otherwise an automatic backup on a large online shelf
    // would fail on every run with an error the user cannot act on.
    if (automatic && contributors.any { it.kind == ShelfBackupKind.Books }) {
      val slimExtras = linkedMapOf<String, JsonElement>()
      var slimBookCount = books.size
      for (contributor in contributors.sortedBy { it.id }) {
        val contributorSelection = selectionFor(contributor, scope) ?: continue
        val contribution = try {
          contributor.saveWithoutBulkData(contributorSelection, scopedBookIds)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Logger.w(e, "WebDAV backup could not read section ${contributor.id}")
          continue
        }
        if (contribution.count == 0) continue
        slimExtras[contributor.id] = contribution.payload
        if (contribution.countsAsBook) slimBookCount += contribution.count
      }
      if (slimExtras != extras) {
        Logger.d("Retrying the automatic WebDAV backup without embedded images")
        val retried = buildPayload(
          books = books,
          extras = slimExtras,
          automatic = automatic,
          deviceId = deviceId,
          target = destination,
          bookCount = slimBookCount,
          settingsCount = settingsCount,
        )
        if (retried != null) return retried
      }
    }
    return WebDavBackupDraftResult.Failure(
      "Backup is too large. Back up fewer books in each file.",
      cause = WebDavFailureCause.TooLarge,
    )
  }

  /** Builds the draft, or null when the encoded payload exceeds the size limit. */
  private fun buildPayload(
    books: List<Book>,
    extras: Map<String, JsonElement>,
    automatic: Boolean,
    deviceId: String,
    target: WebDavBackupTarget?,
    bookCount: Int,
    settingsCount: Int,
  ): WebDavBackupDraftResult.Ready? {
    val payload = WebDavBackup(
      createdAt = "",
      books = books.map { it.toBackupEntry() },
      extras = extras,
      device = deviceName(),
      automatic = automatic,
      deviceId = deviceId,
    )
    // the creation time is left out: it changes on every run
    val fingerprint = sha256(canonical(json.encodeToJsonElement(WebDavBackup.serializer(), payload)).toString())
    val stamped = payload.copy(createdAt = Instant.now().toString())
    val bytes = json.encodeToString(WebDavBackup.serializer(), stamped).toByteArray(Charsets.UTF_8)
    if (bytes.size > WebDavBackup.MAX_BYTES) return null
    return WebDavBackupDraftResult.Ready(
      WebDavBackupDraft(
        bytes = bytes,
        bookCount = bookCount,
        settingsCount = settingsCount,
        fingerprint = fingerprint,
        deviceId = deviceId,
        target = target,
      ),
    )
  }

  /**
   * Uploads without binding a destination or checking caller state before the
   * commit. Only tests use this; production paths pass an expected location so a
   * destination change during the upload cannot be committed silently.
   */
  @VisibleForTesting
  internal suspend fun upload(
    draft: WebDavBackupDraft,
    label: String?,
    protectForeign: Boolean = false,
  ): WebDavBackupResult = operationMutex.withLock {
    uploadLocked(draft, label, protectForeign, null, null, null)
  }

  /** Uploads a draft bound to a displayed destination and optionally checks caller state before commit. */
  public suspend fun upload(
    draft: WebDavBackupDraft,
    label: String?,
    protectForeign: Boolean,
    expectedLocation: WebDavBackupLocation?,
    expectedFileName: String?,
    beforeCommit: suspend () -> Boolean,
  ): WebDavBackupResult = operationMutex.withLock {
    uploadLocked(draft, label, protectForeign, expectedLocation, expectedFileName, beforeCommit)
  }

  private suspend fun uploadLocked(
    draft: WebDavBackupDraft,
    label: String?,
    protectForeign: Boolean,
    expectedLocation: WebDavBackupLocation?,
    expectedFileName: String?,
    beforeCommit: (suspend () -> Boolean)?,
    overwriteCondition: WebDavWriteCondition? = null,
  ): WebDavBackupResult = withContext(Dispatchers.IO) {
    val target = when (val resolved = resolveTarget()) {
      is Target.Ready -> resolved
      Target.NoServer -> return@withContext WebDavBackupResult.NoServer
      Target.NoFolder -> return@withContext WebDavBackupResult.NoFolder
    }
    if (expectedLocation != null && target.location != expectedLocation) return@withContext changedDestination()
    val fileName = expectedFileName ?: WebDavBackup.fileName(label)
    if (expectedFileName != null &&
      (
        expectedLocation == null || !isReadableBackupFileName(expectedFileName) ||
          expectedFileName != WebDavBackup.fileName(label)
        )
    ) {
      return@withContext WebDavBackupResult.Failure("The backup file name is invalid.", cause = WebDavFailureCause.InvalidFileName)
    }
    val draftTarget = draft.target
    if (draftTarget != null && (
        draftTarget.serverId != target.location.serverId ||
          draftTarget.folderUrl?.trimEnd('/') != target.location.folderUrl
        )
    ) {
      return@withContext changedDestination()
    }
    val url = backupUrlForFileName(target.location, fileName)
    try {
      if (beforeCommit != null && !beforeCommit()) return@withContext changedDestination()
      val condition = overwriteCondition ?: if (protectForeign) {
        val current = client.getVersionedBytes(target.server, target.password, url, maxBytes = WebDavBackup.MAX_BYTES.toLong())
        if (current == null) {
          WebDavWriteCondition.Missing
        } else {
          val existing = parseOrNull(current.bytes)
          val entityTag = current.strongEntityTag
          val mine = existing != null && existing.deviceId == draft.deviceId && existing.automatic
          if (!mine) {
            return@withContext WebDavBackupResult.Protected(
              existingBooks = existing?.let { bookCountOf(it) } ?: 0,
              newBooks = draft.bookCount,
            )
          }
          if (entityTag != null) {
            WebDavWriteCondition.MatchingEntityTag(entityTag)
          } else {
            // The file is provably this install's own automatic backup, but the server
            // returned no strong validator (GET may omit ETag, or send a weak one).
            // WebDAV's If header carries entity tags only, so a timestamp precondition
            // cannot protect the MOVE; refusing here would stall the automatic backup
            // on this server forever. Overwriting our own file is the lesser risk.
            Logger.d("Replacing an own automatic backup without a strong entity tag at $url")
            WebDavWriteCondition.Unconditional
          }
        }
      } else {
        WebDavWriteCondition.Unconditional
      }
      try {
        client.putAtomically(
          server = target.server,
          password = target.password,
          url = url,
          bytes = draft.bytes,
          contentType = WebDavBackup.CONTENT_TYPE,
          condition = condition,
        ) {
          val latest = resolveTarget() as? Target.Ready
          val sameTarget = latest != null && latest.location == target.location &&
            latest.server == target.server && latest.password == target.password &&
            (expectedLocation == null || latest.location == expectedLocation) &&
            (
              draftTarget == null || (
                draftTarget.serverId == latest.location.serverId &&
                  draftTarget.folderUrl?.trimEnd('/') == latest.location.folderUrl
                )
              )
          sameTarget && (beforeCommit?.invoke() ?: true)
        }
      } catch (e: WebDavException.Http) {
        if (!protectForeign || e.code != 412) throw e
        return@withContext WebDavBackupResult.Protected(existingBooks = 0, newBooks = draft.bookCount)
      }
      client.invalidateBackupListingsForServer(target.server.id)
      Logger.d("WebDAV backup wrote ${draft.bookCount} books and ${draft.settingsCount} settings to $url")
      WebDavBackupResult.Success(
        bookCount = draft.bookCount,
        serverName = target.location.serverName,
        label = WebDavBackup.normalizedLabel(label),
        settingsCount = draft.settingsCount,
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: WebDavException.Auth) {
      Logger.w(e, "WebDAV backup authentication failed")
      WebDavBackupResult.Failure(e.describe(), httpStatus = 401, cause = WebDavFailureCause.Authentication)
    } catch (e: WebDavException.Forbidden) {
      Logger.w(e, "WebDAV backup access denied")
      WebDavBackupResult.Failure(e.describe(), httpStatus = 403, cause = WebDavFailureCause.AccessDenied)
    } catch (e: WebDavException.Http) {
      Logger.w(e, "WebDAV backup failed")
      WebDavBackupResult.Failure(e.describe(), httpStatus = e.code)
    } catch (e: Exception) {
      Logger.w(e, "WebDAV backup failed")
      WebDavBackupResult.Failure(e.describe(), cause = e.failureCause())
    }
  }

  /**
   * Reads the default backup for [label] without binding the location the user
   * confirmed. Prefer [readFile] for UI paths so a destination change cannot
   * pull a different file than the one listed.
   */
  @VisibleForTesting
  internal suspend fun read(label: String? = null): WebDavBackupReadResult = withContext(Dispatchers.IO) {
    val target = when (val resolved = resolveTarget()) {
      is Target.Ready -> resolved
      Target.NoServer -> return@withContext WebDavBackupReadResult.NoServer
      Target.NoFolder -> return@withContext WebDavBackupReadResult.NoFolder
    }
    val fileName = backupFileName(label)
    readFromTarget(target, fileName, label?.trim()?.ifEmpty { null }, target.location)
  }

  /** Reads the exact ordinary backup file selected from a displayed folder listing. */
  public suspend fun readFile(
    fileName: String,
    expectedLocation: WebDavBackupLocation,
  ): WebDavBackupReadResult = withContext(Dispatchers.IO) {
    if (!isReadableBackupFileName(fileName)) {
      return@withContext WebDavBackupReadResult.Failure("The backup file name is invalid.", cause = WebDavFailureCause.InvalidFileName)
    }
    val target = when (val resolved = resolveTarget()) {
      is Target.Ready -> resolved
      Target.NoServer -> return@withContext WebDavBackupReadResult.NoServer
      Target.NoFolder -> return@withContext WebDavBackupReadResult.NoFolder
    }
    if (target.location != expectedLocation) return@withContext changedReadDestination()
    readFromTarget(target, fileName, WebDavBackup.labelOf(fileName), expectedLocation)
  }

  private suspend fun readFromTarget(
    target: Target.Ready,
    fileName: String,
    label: String?,
    expectedLocation: WebDavBackupLocation,
  ): WebDavBackupReadResult {
    val bytes = try {
      client.getBytes(
        target.server,
        target.password,
        backupUrlForFileName(target.location, fileName),
        maxBytes = WebDavBackup.MAX_BYTES.toLong(),
      )
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w(e, "Could not download the WebDAV backup")
      return WebDavBackupReadResult.Failure(e.describe(), cause = e.failureCause())
    } ?: return WebDavBackupReadResult.NoBackupFile

    if (!sameCurrentTarget(target, expectedLocation)) return changedReadDestination()
    val payload = try {
      decode(bytes)
    } catch (e: Exception) {
      Logger.w(e, "Could not parse the WebDAV backup")
      return WebDavBackupReadResult.Failure(e.describe())
    }
    val books = try {
      (
        payload.books.map { entry ->
          ShelfBackupBook(
            id = entry.id,
            name = entry.name,
            author = entry.author,
            // the progress the backup recorded, so the selection list can show
            // where the book was left even when this device cannot merge it
            chapterLabel = chapterLabelOf(ChapterId(entry.currentChapter)),
            chapterCount = entry.chapterCount.takeIf { it > 0 },
          )
        } +
          extraBooks(payload)
        ).distinctBy { it.id }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      return WebDavBackupReadResult.Failure(e.describe())
    }
    if (!sameCurrentTarget(target, expectedLocation)) return changedReadDestination()
    return WebDavBackupReadResult.Success(
      WebDavBackupSnapshot(
        label = label,
        serverName = target.location.serverName,
        createdAt = payload.createdAt,
        device = payload.device,
        automatic = payload.automatic,
        books = books,
        hasSettings = contributors.any { it.kind == ShelfBackupKind.Settings && it.id in payload.extras },
        payload = payload,
        sourceLocation = target.location,
        hasBookContent = payload.books.isNotEmpty() || bookContributors().any { contributor ->
          payload.extras[contributor.id]?.let(contributor::hasRestorableContent) == true
        },
      ),
    )
  }

  /**
   * Merges the backup file of [label] back into this device without the folder
   * conflict pre-check the UI runs. Prefer the snapshot overload with explicit
   * [WebDavBackupService.restore] folder merges.
   */
  @VisibleForTesting
  internal suspend fun restore(label: String? = null): WebDavRestoreResult {
    return when (val read = read(label)) {
      is WebDavBackupReadResult.Success -> restore(read.snapshot)
      WebDavBackupReadResult.NoServer -> WebDavRestoreResult.NoServer
      WebDavBackupReadResult.NoFolder -> WebDavRestoreResult.NoFolder
      WebDavBackupReadResult.NoBackupFile -> WebDavRestoreResult.NoBackupFile
      is WebDavBackupReadResult.Failure -> WebDavRestoreResult.Failure(read.reason)
    }
  }

  /** Merges [scope] of [snapshot] back into this device. */
  public suspend fun restore(
    snapshot: WebDavBackupSnapshot,
    scope: WebDavBackupScope = WebDavBackupScope.Everything,
    folderMerges: Map<String, String> = emptyMap(),
  ): WebDavRestoreResult = operationMutex.withLock {
    withContext(Dispatchers.IO) {
      val sourceLocation = snapshot.sourceLocation
      if (sourceLocation != null) {
        val current = resolveTarget() as? Target.Ready
        if (current?.location != sourceLocation) return@withContext changedRestoreDestination()
      }
      val payload = snapshot.payload
      if (scope.isEmpty || payload.version !in 1..WebDavBackup.CURRENT_VERSION) {
        return@withContext WebDavRestoreResult.Failure(
          "No compatible content was selected.",
          cause = WebDavFailureCause.NoCompatibleContent,
        )
      }
      val warnings = mutableListOf<String>()
      var restored = 0
      var total = 0
      var missingWebDav = 0
      var settingsRestored = 0
      var prepared = 0
      val restoredBookIdMapping = mutableMapOf<String, String>()
      val skippedBooks = mutableListOf<SkippedBook>()
      val sectionBooks = mutableMapOf<String, ShelfBackupRestoredBook>()
      val selection = effectiveSelection(scope)
      if (selection != null) {
        val local = restoreBooks(payload.books.filter { selection.includes(it.id) }.distinctBy { it.id })
        restoredBookIdMapping.putAll(local.bookIdMapping)
        skippedBooks += local.skipped
        restored += local.restored
        total += local.total
        missingWebDav = local.missingWebDav
        prepared = local.prepared
        warnings += local.warnings
      }
      for (contributor in contributors.sortedWith(compareBy<ShelfBackupContributor> { it.restoreAfterBooks }.thenBy { it.id })) {
        val section = payload.extras[contributor.id] ?: continue
        val contributorSelection = selectionFor(contributor, scope) ?: continue
        val result = try {
          contributor.restore(section, contributorSelection, restoredBookIdMapping, folderMerges)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Logger.w(e, "WebDAV restore skipped section ${contributor.id}")
          warnings += contributor.id
          continue
        }
        restoredBookIdMapping.putAll(result.restoredBookIdMapping)
        sectionBooks.putAll(result.restoredBooks.associateBy { it.backupId })
        warnings += result.warnings.map { "${contributor.id}: $it" }
        when {
          contributor.kind == ShelfBackupKind.Settings -> settingsRestored += result.restored
          result.countsAsBook -> {
            restored += result.restored
            total += result.total
          }
          else -> Logger.d("WebDAV restore merged ${result.restored} of ${result.total} ${contributor.id} entries")
        }
      }
      Logger.d(
        "WebDAV restore merged $restored of $total books ($missingWebDav webdav books missing), " +
          "$settingsRestored settings",
      )
      // One origin lookup for both lists: the id is the only thing the backup
      // and the modules agree on, so it is resolved once and shared.
      val origins = resolvedOrigins((restoredBookIdMapping.keys + skippedBooks.map { it.backupId }).toList())
      WebDavRestoreResult.Success(
        restored = restored,
        total = total,
        serverName = snapshot.serverName,
        label = snapshot.label,
        missingWebDav = missingWebDav,
        settingsRestored = settingsRestored,
        warnings = warnings,
        prepared = prepared,
        books = describeRestoredBooks(restoredBookIdMapping, origins, sectionBooks),
        skipped = skippedBooks.map { it.copy(origin = origins[it.backupId]?.origin) },
      )
    }
  }

  /**
   * What [restore] would do with [snapshot], without writing anything.
   *
   * The book matching is the one [restore] uses, so [WebDavRestoreBookState.Ready]
   * means the restore will merge that book. A missing book is attributed to the
   * module that owns its id: that module is the only place that can say which
   * step is still missing on this device.
   */
  public suspend fun analyze(
    snapshot: WebDavBackupSnapshot,
    scope: WebDavBackupScope = WebDavBackupScope.Everything,
  ): WebDavRestoreAnalysis = withContext(Dispatchers.IO) {
    val payload = snapshot.payload
    val selection = effectiveSelection(scope) ?: return@withContext WebDavRestoreAnalysis(emptyMap())
    val entries = payload.books.filter { selection.includes(it.id) }
    val matched = matchBooks(entries)
    val extra = extraBooks(payload).filter { selection.includes(it.id) }
    val ids = entries.map { it.id } + extra.map { it.id }
    val resolved: Map<String, BackupBookOriginState> = resolvedOrigins(ids)
    val books = buildMap<String, WebDavRestoreBookState> {
      for (entry in entries) {
        val known = resolved[entry.id]
        put(
          entry.id,
          when {
            entry.id in matched -> WebDavRestoreBookState.Ready
            known == null -> WebDavRestoreBookState.Blocked(BackupBookOrigin.Local, BackupBookBlocker.LocalNotImported)
            known.blocker != null -> WebDavRestoreBookState.Blocked(known.origin, checkNotNull(known.blocker))
            else -> WebDavRestoreBookState.Blocked(known.origin, known.origin.missingBookBlocker())
          },
        )
      }
      for (book in extra) {
        val known = resolved[book.id] ?: continue
        val online = known.origin as? BackupBookOrigin.Online ?: continue
        put(book.id, WebDavRestoreBookState.Online(online.source, known.blocker == null))
      }
    }
    // A record that outlived its mapping restores its progress but leaves the
    // shelf without the folder, so it needs the same step as a missing book.
    val unmounted = unmountedIds(entries.map { it.id })
    val autoMount = entries.mapNotNullTo(mutableSetOf()) { entry ->
      val blocked = books[entry.id] as? WebDavRestoreBookState.Blocked
      val needs = when {
        blocked != null -> blocked.origin.isRemoteOrigin() &&
          blocked.blocker != BackupBookBlocker.CloudAccountSignedOut
        entry.id in matched -> entry.id in unmounted
        else -> false
      }
      entry.id.takeIf { needs }
    }
    WebDavRestoreAnalysis(books, autoMount)
  }

  private fun BackupBookOrigin.isRemoteOrigin(): Boolean = when (this) {
    is BackupBookOrigin.WebDav, is BackupBookOrigin.Cloud -> true
    else -> false
  }

  /** The step a ready source still needs before a missing book can exist. */
  private fun BackupBookOrigin.missingBookBlocker(): BackupBookBlocker = when (this) {
    is BackupBookOrigin.WebDav -> BackupBookBlocker.WebDavBookNotOpened
    is BackupBookOrigin.Cloud -> BackupBookBlocker.CloudBookNotOpened
    is BackupBookOrigin.Online -> BackupBookBlocker.OnlineSourceUnavailable
    BackupBookOrigin.Local -> BackupBookBlocker.LocalNotImported
  }

  /**
   * Folders a restore of [scope] would bring back next to one this device
   * already has. Reads only: nothing is written, so the ui can ask the user
   * what to do with them before [restore] runs.
   */
  public suspend fun restoreConflicts(
    snapshot: WebDavBackupSnapshot,
    scope: WebDavBackupScope = WebDavBackupScope.Everything,
  ): List<ShelfBackupFolderConflict> = withContext(Dispatchers.IO) {
    val payload = snapshot.payload
    val selection = effectiveSelection(scope) ?: return@withContext emptyList()
    val bookIdMapping = matchBooks(payload.books.filter { selection.includes(it.id) }).mapValues { it.value.id.value }
    contributors.flatMap { contributor ->
      val section = payload.extras[contributor.id] ?: return@flatMap emptyList()
      val contributorSelection = selectionFor(contributor, scope) ?: return@flatMap emptyList()
      try {
        contributor.restoreConflicts(section, contributorSelection, bookIdMapping)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not check section ${contributor.id} for folder conflicts")
        emptyList()
      }
    }
  }

  private suspend fun restoreBooks(entries: List<WebDavBackupBook>): LocalRestore {
    if (entries.isEmpty()) return LocalRestore(0, 0, 0, emptyList())
    val warnings = mutableListOf<String>()
    val prepared = prepareMissingBooks(entries)
    val matched = matchBooks(entries)
    // Still unmounted after prepare means the source itself is missing here, not
    // just the book record; a local id is never in this set, so it falls through
    // to "the book is not here".
    val unmounted = unmountedIds(entries.map { it.id })
    var restored = 0
    var missingWebDav = 0
    val bookIdMapping = mutableMapOf<String, String>()
    val skipped = mutableListOf<SkippedBook>()
    for (entry in entries) {
      val book = matched[entry.id]
      if (book == null) {
        // a webdav book cannot be recreated here: its chapters come from the
        // server, so it only comes back once its source is registered again
        if (entry.isRemoteBook()) missingWebDav++
        warnings += entry.name
        skipped += SkippedBook(
          backupId = entry.id,
          name = entry.name,
          origin = null,
          reason = if (entry.id in unmounted) {
            WebDavRestoreSkip.SourceMissing
          } else {
            WebDavRestoreSkip.BookMissing
          },
        )
        continue
      }
      try {
        apply(book, entry)
        bookIdMapping[entry.id] = book.id.value
        restored++
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        warnings += entry.name
        Logger.w(e, "Could not restore book ${entry.id}")
        skipped += SkippedBook(
          backupId = entry.id,
          name = entry.name,
          origin = null,
          reason = WebDavRestoreSkip.Failed,
        )
      }
    }
    return LocalRestore(
      restored = restored,
      total = entries.size,
      missingWebDav = missingWebDav,
      warnings = warnings,
      bookIdMapping = bookIdMapping,
      prepared = prepared,
      skipped = skipped,
    )
  }

  /**
   * The books a restore merged, described the way the user sees them.
   *
   * [mapping] is backup id to local id, collected from the book table and from
   * every contributor that restored books of its own. A book the repository
   * knows is described from its record; one that lives outside the table (an
   * online source book, for example) is described by the section that restored
   * it, see [ShelfBackupRestore.restoredBooks]. An id neither side can name is
   * dropped instead of invented.
   */
  private suspend fun describeRestoredBooks(
    mapping: Map<String, String>,
    origins: Map<String, BackupBookOriginState>,
    sectionBooks: Map<String, ShelfBackupRestoredBook>,
  ): List<RestoredBook> {
    if (mapping.isEmpty() && sectionBooks.isEmpty()) return emptyList()
    val books = bookRepository.all().associateBy { it.id.value }
    val described = mapping.mapNotNull { (backupId, localId) ->
      val book = books[localId]
      if (book != null) {
        RestoredBook(
          backupId = backupId,
          bookId = localId,
          name = book.content.name,
          origin = origins[backupId]?.origin,
          chapterLabel = chapterLabelOf(book),
        )
      } else {
        sectionBooks[backupId]?.let { restored ->
          RestoredBook(
            backupId = backupId,
            bookId = restored.bookId,
            name = restored.name,
            origin = origins[backupId]?.origin,
            chapterLabel = restored.chapterLabel,
          )
        }
      }
    }
    // A section may report a book without an id mapping; it still belongs in
    // the list, so it is appended instead of being silently left out.
    val mapped = mapping.keys
    val extra = sectionBooks.filterKeys { it !in mapped }.map { (backupId, restored) ->
      RestoredBook(
        backupId = backupId,
        bookId = restored.bookId,
        name = restored.name,
        origin = origins[backupId]?.origin,
        chapterLabel = restored.chapterLabel,
      )
    }
    return described + extra
  }

  /**
   * The chapter the book is parked on, named the way the folder names it.
   *
   * Azure and WebDAV ids carry a file name, but a cloud drive id is an opaque
   * file id, so an unindexed chapter there has no label at all rather than a
   * hash the user cannot look for.
   */
  private suspend fun chapterLabelOf(book: Book): String? = chapterLabelOf(book.content.currentChapter)

  private suspend fun chapterLabelOf(chapterId: ChapterId): String? {
    val named = try {
      chapterRepo.get(chapterId)?.name?.takeIf { it.isNotBlank() }
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w(e, "Could not read the chapter name of ${chapterId.value}")
      null
    }
    if (named != null) return named
    if (!chapterId.value.startsWith("http")) return null
    val raw = chapterId.value.substringAfterLast('/').substringBefore('?')
    // Uri.decode leaves a literal "+" alone, unlike URLDecoder, which would
    // turn it into a space and rename the episode.
    return Uri.decode(raw).substringBeforeLast('.').takeIf { it.isNotBlank() }
  }

  /**
   * Maps and rebuilds the remote books of [entries] whose source is not ready.
   *
   * A backup only carries ids and progress, so two kinds of book need a step
   * before the user can play them again: one whose folder was never opened
   * here, which has no record to merge into, and one whose record survived a
   * removed mapping, which would restore its progress but leave the shelf
   * without the folder it lives in. Both are mounted and rebuilt before
   * [matchBooks] runs. A book that cannot be prepared is left alone and ends up
   * in the warnings, exactly as before.
   */
  private suspend fun prepareMissingBooks(entries: List<WebDavBackupBook>): Int {
    if (preparers.isEmpty()) {
      Logger.d("WebDAV restore has no preparers, skipping ${entries.size} entries")
      return 0
    }
    val remote = entries.filter { it.isPreparableSource() }
    if (remote.isEmpty()) return 0
    val known = matchBooks(remote).keys
    val unmounted = unmountedIds(remote.map { it.id })
    Logger.d("WebDAV restore prepares ${remote.size} remote books, ${known.size} known, ${unmounted.size} unmounted")
    var prepared = 0
    for (entry in remote) {
      if (entry.id in known && entry.id !in unmounted) continue
      val done = preparers.any { preparer ->
        try {
          preparer.prepare(entry.id, entry.name)
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          Logger.w(e, "Could not prepare the book ${entry.id} for restore")
          false
        }
      }
      if (done) {
        prepared++
        Logger.d("WebDAV restore prepared the remote book ${entry.id}")
      } else {
        Logger.d("WebDAV restore could not prepare the remote book ${entry.id}")
      }
    }
    return prepared
  }

  /** The remote ids whose source is no longer mounted here. */
  private suspend fun unmountedIds(bookIds: List<String>): Set<String> {
    val states = mountedStates(bookIds)
    if (states.isEmpty()) return emptySet()
    return bookIds.filterTo(mutableSetOf()) { states[it] == false }
  }

  /** The book of this device each backup entry belongs to, without touching either. */
  private suspend fun matchBooks(entries: List<WebDavBackupBook>): Map<String, Book> {
    if (entries.isEmpty()) return emptyMap()
    val local = bookRepository.all()
    val byId = local.associateBy { it.id.value }
    // Cross-device: an iOS backup writes webdav book ids and chapters as urls
    // from *its* server address, and the same nas often has a different
    // host:port per device (lan vs. public). Index the local webdav books by
    // their folder url and by the decoded path, which is the part that stays
    // stable across addresses.
    val byRemoteFolder = mutableMapOf<String, MutableSet<Book>>()
    val byRemotePath = mutableMapOf<String, MutableSet<Book>>()
    for (book in local) {
      val folder = book.content.chapters.firstOrNull()?.value
        ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
        ?.trimEnd('/')
        ?.substringBeforeLast('/')
        ?: continue
      normalizeRemoteUrl(folder).let { url ->
        byRemoteFolder.getOrPut(url) { mutableSetOf() } += book
        byRemoteFolder.getOrPut(Uri.decode(url)) { mutableSetOf() } += book
      }
      folder.toUri().path?.takeIf { it.isNotEmpty() }?.let { path ->
        byRemotePath.getOrPut(path) { mutableSetOf() } += book
      }
    }
    val byFallback = local.filterNot { it.id.toUri().scheme == "cloud" }.groupBy { it.fallbackKey() }
    val matched = entries.mapNotNull { entry -> byId[entry.id]?.let { entry.id to it } }.toMap().toMutableMap()
    val exactBookIds = matched.values.mapTo(mutableSetOf()) { it.id }
    val inferred = entries.mapNotNull { entry ->
      if (entry.id in matched || entry.id.toUri().scheme == "cloud") return@mapNotNull null
      val book = byRemoteFolder[entry.id]?.singleOrNull()
        ?: Uri.decode(entry.id).let { byRemoteFolder[it]?.singleOrNull() }
        ?: entry.id.toUri().path?.let { byRemotePath[it]?.singleOrNull() }
        ?: byFallback[entry.fallbackKey()]?.singleOrNull()
      book?.takeUnless { it.id in exactBookIds }?.let { entry.id to it }
    }
    // Reserve exact identities before inference, then reject competing guesses
    // together so entry order cannot decide which backup overwrites a book.
    for (candidates in inferred.groupBy { it.second.id }.values) {
      val (backupId, book) = candidates.singleOrNull() ?: continue
      matched[backupId] = book
    }
    return matched
  }

  /**
   * The backups that exist in the configured folder, newest first.
   *
   * Staging files left behind by an interrupted upload are included so the
   * cleanup screen can reclaim their space; every other caller works with
   * [WebDavBackupListResult.Success.restorable] instead.
   */
  public suspend fun backups(): WebDavBackupListResult = withContext(Dispatchers.IO) {
    val target = when (val target = resolveTarget()) {
      is Target.Ready -> target
      Target.NoServer -> return@withContext WebDavBackupListResult.NoServer
      Target.NoFolder -> return@withContext WebDavBackupListResult.NoFolder
    }
    val folder = backupFolder(target) ?: return@withContext WebDavBackupListResult.NoFolder
    try {
      val items = backupItems(client.listBackupResources(target.server, target.password, folder.toString()), folder)
        .sortedByDescending { it.lastModified }
      WebDavBackupListResult.Success(items = items, serverName = target.location.serverName)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Logger.w(e, "Could not list the WebDAV backups")
      WebDavBackupListResult.Failure(e.describe(), cause = e.failureCause())
    }
  }

  /** Deletes only explicitly selected, freshly listed ordinary backup files in [expectedLocation]. */
  public suspend fun deleteBackups(
    fileNames: Set<String>,
    expectedLocation: WebDavBackupLocation,
  ): WebDavBackupDeleteResult = operationMutex.withLock {
    withContext(Dispatchers.IO) {
      val selected = fileNames.toSet()
      try {
        val target = when (val resolved = resolveTarget()) {
          is Target.Ready -> resolved
          Target.NoServer -> return@withContext WebDavBackupDeleteResult.NoServer
          Target.NoFolder -> return@withContext WebDavBackupDeleteResult.NoFolder
        }
        if (target.location != expectedLocation) return@withContext WebDavBackupDeleteResult.TargetChanged
        val folder = backupFolder(target) ?: return@withContext WebDavBackupDeleteResult.NoFolder
        if (selected.any { !isDeletableBackupFileName(it) }) {
          return@withContext WebDavBackupDeleteResult.Failure("Invalid backup file selection.", cause = WebDavFailureCause.InvalidFileName)
        }
        if (selected.isEmpty()) return@withContext WebDavBackupDeleteResult.Completed(emptySet(), emptySet())
        val available = backupResources(client.listBackupResources(target.server, target.password, folder.toString()), folder)
        val deleted = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        val unsupported = linkedSetOf<String>()
        for (fileName in selected) {
          val resource = available[fileName]
          val expected = resource?.takeIf { it.isRegularFile }?.entityTag?.trim()?.let { tag ->
            runCatching { WebDavWriteCondition.MatchingEntityTag(tag) }.getOrNull()
          }
          if (expected == null) {
            // Without a strong validator a conditional DELETE is impossible, and an
            // unconditional one could remove a file another device just wrote. Report
            // it separately: retrying cannot help until the server sends validators.
            unsupported += fileName
            continue
          }
          val current = resolveTarget() as? Target.Ready
          if (current == null || current.location != expectedLocation ||
            current.server != target.server || current.password != target.password || backupFolder(current) != folder
          ) {
            return@withContext WebDavBackupDeleteResult.TargetChanged
          }
          try {
            client.delete(
              target.server,
              target.password,
              folder.newBuilder().addPathSegment(fileName).build().toString(),
              expected,
            )
            deleted += fileName
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            Logger.w(e, "Could not delete a selected WebDAV backup")
            failed += fileName
          }
        }
        WebDavBackupDeleteResult.Completed(deleted = deleted, failed = failed, unsupported = unsupported)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Logger.w(e, "Could not delete the selected WebDAV backups")
        WebDavBackupDeleteResult.Failure(e.describe(), cause = e.failureCause())
      }
    }
  }

  /** A file this app may delete: a backup, or a staging file an interrupted upload left behind. */
  private fun isDeletableBackupFileName(fileName: String): Boolean {
    return (WebDavBackup.isBackupFile(fileName) || WebDavBackup.isStagingFile(fileName)) &&
      isSafeBackupPathSegment(fileName)
  }

  /** A file this app may read or take over: a staging file is not a backup. */
  private fun isReadableBackupFileName(fileName: String): Boolean {
    return WebDavBackup.isBackupFile(fileName) && isSafeBackupPathSegment(fileName)
  }

  private fun backupItems(
    resources: List<WebDavResource>,
    folder: HttpUrl,
  ): List<WebDavBackupItem> {
    return backupResources(resources, folder).map { (fileName, resource) ->
      WebDavBackupItem(
        label = WebDavBackup.labelOf(fileName),
        fileName = fileName,
        lastModified = resource.lastModified,
        size = resource.contentLength,
        isStaging = WebDavBackup.isStagingFile(fileName),
      )
    }
  }

  private fun backupResources(
    resources: List<WebDavResource>,
    folder: HttpUrl,
  ): Map<String, WebDavResource> {
    return resources.groupBy { backupFileName(it.url, folder) }.mapNotNull { (fileName, entries) ->
      val resource = entries.singleOrNull() ?: return@mapNotNull null
      if (fileName == null || resource.isDirectory || resource.url.endsWith('/')) return@mapNotNull null
      fileName to resource
    }.toMap()
  }

  private fun backupFileName(
    value: String,
    folder: HttpUrl,
  ): String? {
    val url = strictBackupUrl(value) ?: return null
    if (url.scheme != folder.scheme || url.host != folder.host || url.port != folder.port) return null
    val parent = folder.encodedPath.trimEnd('/') + "/"
    val path = url.encodedPath.trimEnd('/')
    if (!path.startsWith(parent)) return null
    val child = path.removePrefix(parent)
    if (child.isEmpty() || '/' in child) return null
    val fileName = Uri.decode(child)
    return fileName.takeIf(::isDeletableBackupFileName)
  }

  private fun backupFolder(target: Target.Ready): HttpUrl? {
    val folder = strictBackupUrl(target.location.folderUrl) ?: return null
    for (baseUrl in listOf(target.location.serverBaseUrl, target.server.baseUrl)) {
      val base = strictBackupUrl(baseUrl) ?: return null
      if (folder.scheme != base.scheme || folder.host != base.host || folder.port != base.port) return null
      val basePath = base.encodedPath.trimEnd('/')
      val folderPath = folder.encodedPath.trimEnd('/')
      if (folderPath != basePath && !folderPath.startsWith("$basePath/")) return null
    }
    return folder.newBuilder().encodedPath(folder.encodedPath.trimEnd('/') + "/").build()
  }

  private fun isBackupFolderWithinServer(
    server: WebDavServer,
    folderUrl: String,
  ): Boolean {
    val folder = strictBackupUrl(folderUrl) ?: return false
    val base = strictBackupUrl(server.baseUrl) ?: return false
    if (folder.scheme != base.scheme || folder.host != base.host || folder.port != base.port) return false
    val basePath = base.encodedPath.trimEnd('/')
    val folderPath = folder.encodedPath.trimEnd('/')
    return folderPath == basePath || folderPath.startsWith("$basePath/")
  }

  private fun bookContributors(): List<ShelfBackupContributor> {
    return contributors.filter { it.kind == ShelfBackupKind.Books }
  }

  /** What [contributor] covers of [scope], null when it is not part of it. */
  private fun selectionFor(
    contributor: ShelfBackupContributor,
    scope: WebDavBackupScope,
  ): BackupBookSelection? {
    return when (contributor.kind) {
      ShelfBackupKind.Books -> effectiveSelection(scope)
      ShelfBackupKind.Settings -> if (scope.settings) BackupBookSelection.All else null
    }
  }

  /** Books the sections of [backup] hold, online books for example. */
  private fun extraBooks(backup: WebDavBackup): List<ShelfBackupBook> {
    return bookContributors().flatMap { contributor ->
      val section = backup.extras[contributor.id] ?: return@flatMap emptyList()
      try {
        contributor.booksIn(section)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw IllegalArgumentException("Could not read the books of section ${contributor.id}", e)
      }
    }
  }

  private fun effectiveSelection(scope: WebDavBackupScope): BackupBookSelection? {
    return scope.books?.takeUnless { it is BackupBookSelection.Only && it.ids.isEmpty() }
  }

  private fun canonical(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
    is JsonArray -> JsonArray(value.map(::canonical))
    else -> value
  }

  private fun decode(bytes: ByteArray): WebDavBackup {
    val backup = json.decodeFromString(WebDavBackup.serializer(), bytes.toString(Charsets.UTF_8))
    require(backup.version in 1..WebDavBackup.CURRENT_VERSION) { "Unsupported backup version: ${backup.version}" }
    require(backup.books.map { it.id }.distinct().size == backup.books.size) { "Duplicate book identifiers in backup" }
    require(
      backup.books.all {
        it.id.isNotBlank() && it.chapterCount >= 0 && it.playbackSpeed.isFinite() && it.playbackSpeed > 0 && it.gain.isFinite()
      },
    ) { "Invalid book data in backup" }
    return backup
  }

  private fun bookCountOf(backup: WebDavBackup): Int = backup.books.size + extraBooks(backup).size

  private fun parseOrNull(bytes: ByteArray): WebDavBackup? {
    return try {
      decode(bytes)
    } catch (e: Exception) {
      Logger.w(e, "The existing backup could not be parsed")
      null
    }
  }

  /** A random id of this install, created with the first backup. */
  private suspend fun deviceId(): String {
    targetStore.data.first().deviceId?.let { return it }
    val updated = targetStore.updateData { current ->
      if (current.deviceId != null) current else current.copy(deviceId = UUID.randomUUID().toString())
    }
    return checkNotNull(updated.deviceId)
  }

  private fun deviceName(): String? {
    // null in plain jvm tests, where android.os.Build is a stub
    val model: String? = Build.MODEL
    return model?.trim()?.takeIf { it.isNotEmpty() }
  }

  private fun sha256(text: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString(separator = "") { "%02x".format(it) }
  }

  private suspend fun apply(
    book: Book,
    entry: WebDavBackupBook,
  ) {
    // the stored chapter may be gone (a file was replaced), in that case the
    // first chapter is the only position that is safe to write. A backup from
    // another device stores the chapter as a url of *its* server address, so
    // compare the decoded path before giving up (lan vs. public address).
    val chapter = book.content.chapters.firstOrNull { it.value == entry.currentChapter }
      ?: book.content.chapters.firstOrNull { it.value.sameRemoteFile(entry.currentChapter) }
      ?: book.content.chapters.firstOrNull()
      ?: return
    val duration = book.chapters.firstOrNull { it.id == chapter }?.duration ?: 0L
    val matchesSavedChapter = chapter.value == entry.currentChapter || chapter.value.sameRemoteFile(entry.currentChapter)
    val savedPosition = if (matchesSavedChapter) entry.positionInChapter.coerceAtLeast(0L) else 0L
    val lastPlayedAt = runCatching { Instant.parse(entry.lastPlayedAt) }.getOrNull()
    bookRepository.restoreBook(book.id) { content ->
      content.copy(
        currentChapter = chapter,
        positionInChapter = if (duration > 0) savedPosition.coerceAtMost(duration) else savedPosition,
        isActive = entry.isActive,
        playbackSpeed = entry.playbackSpeed,
        skipSilence = entry.skipSilence,
        skipIntro = entry.skipIntro.coerceAtLeast(0L),
        skipOutro = entry.skipOutro.coerceAtLeast(0L),
        gain = entry.gain,
        lastPlayedAt = lastPlayedAt ?: content.lastPlayedAt,
      )
    }
  }

  private fun Book.toBackupEntry(): WebDavBackupBook {
    return WebDavBackupBook(
      id = id.value,
      name = content.name,
      author = content.author,
      isActive = content.isActive,
      currentChapter = content.currentChapter.value,
      positionInChapter = content.positionInChapter,
      lastPlayedAt = content.lastPlayedAt.toString(),
      playbackSpeed = content.playbackSpeed,
      skipSilence = content.skipSilence,
      skipIntro = content.skipIntro,
      skipOutro = content.skipOutro,
      gain = content.gain,
      chapterCount = content.chapters.size,
      totalDurationMs = duration,
    )
  }

  private fun Book.fallbackKey(): String {
    return "${content.name}|${content.chapters.size}|$duration"
  }

  private fun WebDavBackupBook.fallbackKey(): String {
    return "$name|$chapterCount|$totalDurationMs"
  }

  /** True for books served over http(s), which is every webdav book. */
  private fun WebDavBackupBook.isRemoteBook(): Boolean {
    return id.startsWith("http://") || id.startsWith("https://")
  }

  /**
   * Sources a preparer can mount and rebuild.
   *
   * [isRemoteBook] only covers the WebDAV ids that [WebDavRestoreResult.Success.missingWebDav]
   * counts; a cloud drive book is prepared the same way but never reported there.
   */
  private fun WebDavBackupBook.isPreparableSource(): Boolean {
    return isRemoteBook() || id.startsWith("cloud://")
  }

  /**
   * Cross-device chapter match: both sides store the audio file url of the
   * chapter, but each device may address the server through a different host.
   * The decoded path is the part that stays equal.
   */
  private fun String.sameRemoteFile(other: String): Boolean {
    if (this == other) return true
    if (this.toUri().scheme == "cloud" || other.toUri().scheme == "cloud") return false
    val a = this.toUri().path ?: return false
    val b = other.toUri().path ?: return false
    return a.isNotEmpty() && a == b
  }

  /**
   * A folder only counts while its server is still configured; without a
   * picked folder there is no location at all, a backup never guesses one.
   */
  private fun locationOf(
    target: WebDavBackupTarget,
    servers: List<WebDavServer>,
  ): WebDavBackupLocation? {
    if (!target.isConfigured) return null
    val server = servers.firstOrNull { it.id == target.serverId } ?: return null
    if (!isBackupFolderWithinServer(server, target.folderUrl.orEmpty())) return null
    return WebDavBackupLocation(
      serverId = server.id,
      serverName = server.name,
      serverBaseUrl = server.baseUrl.trimEnd('/'),
      folderUrl = target.folderUrl.orEmpty().trimEnd('/'),
    )
  }

  private suspend fun resolveTarget(): Target {
    val target = targetStore.data.first()
    val servers = serversStore.data.first()
    if (servers.isEmpty()) return Target.NoServer
    if (!target.isConfigured) return Target.NoFolder
    val server = servers.firstOrNull { it.id == target.serverId } ?: return Target.NoFolder
    if (!isBackupFolderWithinServer(server, target.folderUrl.orEmpty())) return Target.NoFolder
    // a password that cannot be decrypted (reinstall) is the same dead end as
    // no server at all: the folder cannot be reached either way
    val resolved = resolver.byId(server.id) ?: return Target.NoServer
    if (!isBackupFolderWithinServer(resolved.server, target.folderUrl.orEmpty())) return Target.NoFolder
    return Target.Ready(
      location = WebDavBackupLocation(
        serverId = server.id,
        serverName = server.name,
        serverBaseUrl = server.baseUrl.trimEnd('/'),
        folderUrl = target.folderUrl.orEmpty().trimEnd('/'),
      ),
      server = resolved.server,
      password = resolved.password,
    )
  }

  private fun backupFileName(label: String?): String {
    // Older builds allowed punctuation that new names normalize. Preserve those names when reading.
    val legacyLabel = label?.trim()?.replace('/', '_')?.replace('\\', '_')?.take(64)?.takeIf { it.isNotEmpty() }
    return if (legacyLabel != null) {
      "${WebDavBackup.FILE_PREFIX}$legacyLabel${WebDavBackup.FILE_SUFFIX}"
    } else {
      WebDavBackup.fileName(label)
    }
  }

  private fun backupUrlForFileName(
    location: WebDavBackupLocation,
    fileName: String,
  ): String {
    return "${location.folderUrl.trimEnd('/')}/${Uri.encode(fileName)}"
  }

  private suspend fun sameCurrentTarget(
    expected: Target.Ready,
    expectedLocation: WebDavBackupLocation,
  ): Boolean {
    val current = resolveTarget() as? Target.Ready ?: return false
    return current.location == expectedLocation && current.location == expected.location &&
      current.server == expected.server && current.password == expected.password
  }

  private fun changedDestination(): WebDavBackupResult.Failure {
    return WebDavBackupResult.Failure("The backup destination changed. Please try again.", cause = WebDavFailureCause.DestinationChanged)
  }

  private fun changedReadDestination(): WebDavBackupReadResult.Failure {
    return WebDavBackupReadResult.Failure(
      "The backup destination changed. Please try again.",
      cause = WebDavFailureCause.DestinationChanged,
    )
  }

  private fun changedRestoreDestination(): WebDavRestoreResult.Failure {
    return WebDavRestoreResult.Failure("The backup destination changed. Please try again.", cause = WebDavFailureCause.DestinationChanged)
  }

  private fun Exception.describe(): String {
    return message?.takeIf { it.isNotBlank() } ?: this::class.simpleName ?: "unknown error"
  }

  private fun Exception.failureCause(): WebDavFailureCause? = when (this) {
    is WebDavException.Auth -> WebDavFailureCause.Authentication
    is WebDavException.Forbidden -> WebDavFailureCause.AccessDenied
    else -> null
  }

  private class LocalRestore(
    val restored: Int,
    val total: Int,
    val missingWebDav: Int,
    val warnings: List<String>,
    val bookIdMapping: Map<String, String> = emptyMap(),
    val prepared: Int = 0,
    val skipped: List<SkippedBook> = emptyList(),
  )

  private sealed interface Target {
    data object NoServer : Target

    data object NoFolder : Target

    class Ready(
      val location: WebDavBackupLocation,
      val server: WebDavServer,
      val password: String,
    ) : Target
  }
}

/**
 * How many books the importer is still working on, as opposed to books a
 * refresh re-reads: a book counts when the importer found more chapters than
 * are stored, or when it is not stored at all yet.
 *
 * The importer writes the first analyzed batch right away so the book shows up
 * on the shelf, so a book that is still importing looks complete at the
 * database level - its chapter list simply holds the first 20 of 160 chapters.
 * A backup taken then would carry that truncated book, and restoring it could
 * not put it back.
 */
internal fun unfinishedImports(
  stored: Map<BookId, Int>,
  pending: Map<BookId, Int>,
): Int {
  return pending.count { (id, total) ->
    val storedChapters = stored[id] ?: return@count true
    total > storedChapters
  }
}
