package voice.core.webdav

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import voice.core.data.backup.BackupBookOrigin
import voice.core.data.backup.BackupBookSelection
import voice.core.data.backup.ShelfBackupBook

/**
 * The shelf state that is worth keeping across devices: which books are on the
 * shelf and where playback stopped in each of them.
 *
 * Only books that exist on the current device are restored. A backup is not a
 * way to import books: the chapters and the audio files behind them stay a
 * local (or a WebDAV source) concern, see [WebDavBackupService.restore].
 */
@Serializable
public data class WebDavBackup(
  val version: Int = CURRENT_VERSION,
  val createdAt: String,
  val books: List<WebDavBackupBook>,
  /**
   * Shelf sections that do not live in the Room table, keyed by the
   * [voice.core.data.backup.ShelfBackupContributor.id] that wrote them.
   */
  val extras: Map<String, JsonElement> = emptyMap(),
  /** The device that wrote the backup, shown before restoring it. */
  val device: String? = null,
  /** Whether the automatic backup wrote this file. */
  val automatic: Boolean = false,
  /**
   * Random id of the app install that wrote the file. The automatic backup
   * only overwrites an automatic file of this same install.
   */
  val deviceId: String? = null,
) {

  public companion object {
    public const val CURRENT_VERSION: Int = 3

    /** Stored next to the server's base directory, so no collection has to be created. */
    public const val FILE_NAME: String = ".timbre-backup.json"

    /** Labelled backups sit next to the default one. */
    public const val FILE_PREFIX: String = ".timbre-backup-"

    public const val FILE_SUFFIX: String = ".json"

    public const val CONTENT_TYPE: String = "application/json"

    public const val MAX_BYTES: Int = 64 * 1024 * 1024

    /** Longest label that still fits into a file name. */
    private const val MAX_LABEL_LENGTH: Int = 64

    /** The file [label] is written to; a blank label is the unnamed default backup. */
    public fun fileName(label: String?): String {
      val clean = normalizedLabel(label)
      return if (clean == null) FILE_NAME else "$FILE_PREFIX$clean$FILE_SUFFIX"
    }

    /** A portable label; callers use this same value for display and collision checks. */
    public fun normalizedLabel(label: String?): String? {
      val clean = label?.trim()?.map { character ->
        if (character.code < 32 || character in "/\\:*?\"<>|") '_' else character
      }?.joinToString("")?.take(MAX_LABEL_LENGTH)?.trimEnd('.', ' ')
      return clean?.takeIf { it.isNotEmpty() }
    }

    /** The label a file name carries, null for the unnamed default backup. */
    public fun labelOf(fileName: String): String? {
      if (fileName == FILE_NAME) return null
      if (!fileName.startsWith(FILE_PREFIX) || !fileName.endsWith(FILE_SUFFIX)) return null
      return fileName.removePrefix(FILE_PREFIX).removeSuffix(FILE_SUFFIX).ifEmpty { null }
    }

    /** True for the default backup and every labelled one. */
    public fun isBackupFile(fileName: String): Boolean {
      return fileName == FILE_NAME || labelOf(fileName) != null
    }

    /**
     * True for a staging file [WebDavClient.putAtomically] left behind when the
     * process died between the upload and the MOVE. These are never listed as
     * backups, so without this check they would accumulate unnoticed.
     */
    public fun isStagingFile(fileName: String): Boolean {
      if (!fileName.startsWith(STAGING_PREFIX) || !fileName.endsWith(STAGING_SUFFIX)) return false
      val id = fileName.removePrefix(STAGING_PREFIX).removeSuffix(STAGING_SUFFIX)
      if (id.isEmpty()) return false
      return id.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == '-' }
    }

    internal const val STAGING_PREFIX: String = ".timbre-"
    internal const val STAGING_SUFFIX: String = ".upload"
  }
}

@Serializable
public data class WebDavBackupBook(
  val id: String,
  val name: String,
  val author: String? = null,
  /** Whether the book sits on the shelf. */
  val isActive: Boolean,
  val currentChapter: String,
  val positionInChapter: Long,
  val lastPlayedAt: String,
  val playbackSpeed: Float,
  val skipSilence: Boolean,
  val skipIntro: Long = 0L,
  val skipOutro: Long = 0L,
  val gain: Float = 0f,
  /** Matching hints for a device where the book id changed. */
  val chapterCount: Int,
  val totalDurationMs: Long,
)

/** Outcome of uploading the shelf to a WebDAV server. */
public sealed interface WebDavBackupResult {
  public class Success(
    public val bookCount: Int,
    public val serverName: String,
    public val label: String?,
    /** App settings the backup holds, 0 when it holds none. */
    public val settingsCount: Int = 0,
  ) : WebDavBackupResult

  /** No WebDAV server is configured, or its password cannot be decrypted. */
  public data object NoServer : WebDavBackupResult

  /** A server is there, but no backup folder was picked yet. */
  public data object NoFolder : WebDavBackupResult

  /** The shelf holds nothing, so writing would only destroy the previous backup. */
  public data object EmptyShelf : WebDavBackupResult

  /** [count] books are still being indexed, their chapters are not stored yet. */
  public class BooksLoading(public val count: Int) : WebDavBackupResult

  /**
   * The existing file is manual, unreadable, or belongs to another install,
   * so it was left alone. Only the automatic backup
   * asks for this check.
   */
  public class Protected(
    public val existingBooks: Int,
    public val newBooks: Int,
  ) : WebDavBackupResult

  /**
   * [httpStatus] is the status the server answered the write with, when the
   * failure was an HTTP one: a 403/405 tells the user the folder is not
   * writable instead of showing a raw status line.
   *
   * [cause] names the known failure so the UI can show a translated message;
   * [reason] stays as the diagnostic detail for logging and for causes the UI
   * does not know about.
   */
  public class Failure(
    public val reason: String,
    public val httpStatus: Int? = null,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavBackupResult
}

/**
 * A failure the UI can translate. Anything not listed here is reported through
 * the diagnostic message only, because it carries a server or platform detail.
 */
public enum class WebDavFailureCause {
  /** A book in the selection no longer exists on the shelf. */
  BooksUnavailable,

  /** The payload exceeds [WebDavBackup.MAX_BYTES]. */
  TooLarge,

  /** The file name cannot be used for a backup. */
  InvalidFileName,

  /** The destination changed between listing and writing. */
  DestinationChanged,

  /** Nothing restorable was selected. */
  NoCompatibleContent,

  /** The server rejected the credentials (401). */
  Authentication,

  /** The credentials were accepted or absent, but the server refused access (403). */
  AccessDenied,
}

/** One book a restore merged, and the chapter its progress now points at. */
public data class RestoredBook(
  /** The id the backup used, which stays unique even if two entries map to one book. */
  public val backupId: String,
  public val bookId: String,
  public val name: String,
  /** Where the book came from, null when no module claimed its id. */
  public val origin: BackupBookOrigin?,
  /**
   * The chapter the saved position falls on, as the user sees it in the folder,
   * for example `001`. Null when the chapter name could not be read.
   */
  public val chapterLabel: String?,
)

/** One book a restore left alone. */
public data class SkippedBook(
  public val backupId: String,
  public val name: String,
  public val origin: BackupBookOrigin?,
  public val reason: WebDavRestoreSkip,
)

/** Why a restore did not merge a book. */
public enum class WebDavRestoreSkip {
  /** The server, account or folder the book lives in is not registered here. */
  SourceMissing,

  /** The source is there but the book has no record here and could not be rebuilt. */
  BookMissing,

  /** Writing the progress failed; the book keeps the state it had. */
  Failed,
}

/** Outcome of pulling a backup back into the local database. */
public sealed interface WebDavRestoreResult {
  public class Success(
    public val restored: Int,
    public val total: Int,
    public val serverName: String,
    public val label: String?,
    /**
     * Books the backup carries that live on a WebDAV server and are missing
     * here. Their chapters come from the server, so restore cannot put them
     * back: the source has to be added again, and only then can their progress
     * be merged. The ui says so instead of silently reporting a partial count.
     */
    public val missingWebDav: Int = 0,
    /** App settings written back, 0 when the restore left them alone. */
    public val settingsRestored: Int = 0,
    /** Sections or books that could not be fully restored. */
    public val warnings: List<String> = emptyList(),
    /** Folders the restore had to mount and rebuild to make its books restorable. */
    public val prepared: Int = 0,
    /**
     * One entry per book whose progress was merged, in the order the database
     * returned them. Each carries the chapter the saved position points at, so
     * the ui can tell the user which episode to reopen.
     */
    public val books: List<RestoredBook> = emptyList(),
    /** Books the restore left alone, with the step that was missing. */
    public val skipped: List<SkippedBook> = emptyList(),
  ) : WebDavRestoreResult

  public data object NoServer : WebDavRestoreResult

  /** A server is there, but no backup folder was picked yet. */
  public data object NoFolder : WebDavRestoreResult

  /** The server answered, but the backup file is not there. */
  public data object NoBackupFile : WebDavRestoreResult

  public class Failure(
    public val reason: String,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavRestoreResult
}

/** One backup file found in the backup folder. */
public data class WebDavBackupItem(
  /** Null for the unnamed default backup. */
  val label: String?,
  val fileName: String,
  val lastModified: Long,
  val size: Long,
  /**
   * True for a staging file an interrupted upload left behind. It is not a
   * backup and cannot be restored, but it occupies space on the server, so the
   * cleanup screen offers it for deletion.
   */
  val isStaging: Boolean = false,
)

/** Outcome of listing the backups in the configured folder. */
public sealed interface WebDavBackupListResult {
  public class Success(
    public val items: List<WebDavBackupItem>,
    public val serverName: String,
  ) : WebDavBackupListResult {
    /**
     * The entries a backup or restore flow may use. [items] also carries staging
     * files an interrupted upload left behind, which cannot be read as backups.
     */
    public val restorable: List<WebDavBackupItem>
      get() = items.filterNot { it.isStaging }
  }

  public data object NoServer : WebDavBackupListResult

  public data object NoFolder : WebDavBackupListResult

  public class Failure(
    public val reason: String,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavBackupListResult
}

/** Outcome of deleting explicitly selected backup files. */
public sealed interface WebDavBackupDeleteResult {
  public class Completed(
    public val deleted: Set<String>,
    /**
     * Files the server refused or that failed while being deleted. Retrying may
     * succeed, so the UI keeps them selected.
     */
    public val failed: Set<String>,
    /**
     * Files that cannot be deleted safely because the listing carried no strong
     * entity tag, or no regular-file type. A conditional DELETE is required to
     * avoid removing a file someone else just wrote, so these stay untouched.
     * Retrying changes nothing until the server reports validators.
     */
    public val unsupported: Set<String> = emptySet(),
  ) : WebDavBackupDeleteResult

  public data object NoServer : WebDavBackupDeleteResult

  public data object NoFolder : WebDavBackupDeleteResult

  /** The configured destination no longer matches the user's selection. */
  public data object TargetChanged : WebDavBackupDeleteResult

  public class Failure(
    public val reason: String,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavBackupDeleteResult
}

/** What a backup or a restore covers. */
public data class WebDavBackupScope(
  /** Which books, with their bookmarks; null leaves the books out. */
  val books: BackupBookSelection? = BackupBookSelection.All,
  /** Whether the app settings are part of it. */
  val settings: Boolean = true,
) {
  public val isEmpty: Boolean
    get() = (books == null || (books is BackupBookSelection.Only && books.ids.isEmpty())) && !settings

  public companion object {
    public val Everything: WebDavBackupScope = WebDavBackupScope()
  }
}

/** A backup built on this device and not uploaded yet, see [WebDavBackupService.prepare]. */
public class WebDavBackupDraft(
  internal val bytes: ByteArray,
  /** Books the backup holds, online books included. */
  public val bookCount: Int,
  /** App settings the backup holds. */
  public val settingsCount: Int,
  /** Hash of the content without its creation time: equal while nothing changed. */
  public val fingerprint: String,
  internal val deviceId: String,
  internal val target: WebDavBackupTarget? = null,
)

public sealed interface WebDavBackupDraftResult {
  public class Ready(public val draft: WebDavBackupDraft) : WebDavBackupDraftResult

  /** Nothing to write; an upload would only replace a usable backup with nothing. */
  public data object EmptyShelf : WebDavBackupDraftResult

  /** [count] books are still being indexed, their chapters are not stored yet. */
  public class BooksLoading(public val count: Int) : WebDavBackupDraftResult

  public class Failure(
    public val reason: String,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavBackupDraftResult
}

/** A backup file read from the server, inspected before it is restored. */
public class WebDavBackupSnapshot(
  /** Null for the unnamed default backup. */
  public val label: String?,
  public val serverName: String,
  public val createdAt: String,
  public val device: String?,
  public val automatic: Boolean,
  /** Every book the backup holds, online books included. */
  public val books: List<ShelfBackupBook>,
  /** Whether the backup carries app settings that this version can restore. */
  public val hasSettings: Boolean,
  internal val payload: WebDavBackup,
  /** The configured destination the snapshot was read from, when known. */
  public val sourceLocation: WebDavBackupLocation? = null,
  /** Whether its book scope has restorable data, even when no book record is selectable. */
  public val hasBookContent: Boolean = books.isNotEmpty(),
)

public sealed interface WebDavBackupReadResult {
  public class Success(public val snapshot: WebDavBackupSnapshot) : WebDavBackupReadResult

  public data object NoServer : WebDavBackupReadResult

  public data object NoFolder : WebDavBackupReadResult

  public data object NoBackupFile : WebDavBackupReadResult

  public class Failure(
    public val reason: String,
    public val cause: WebDavFailureCause? = null,
  ) : WebDavBackupReadResult
}
