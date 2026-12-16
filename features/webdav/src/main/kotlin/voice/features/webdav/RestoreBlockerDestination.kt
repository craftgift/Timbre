package voice.features.webdav

import voice.core.data.backup.BackupBookBlocker
import voice.core.data.backup.BackupBookOrigin
import voice.core.webdav.WebDavRestoreBookState
import voice.navigation.Destination
import voice.navigation.Origin

/**
 * The screen that can turn [state] from blocked into restorable.
 *
 * Every blocker has exactly one place that resolves it, so the mapping stays a
 * pure function instead of branching inside the composable. A null result means
 * nothing on this device can fix it (a local file has to be imported, an online
 * source is managed elsewhere).
 */
internal fun restoreBlockerDestination(
  state: WebDavRestoreBookState.Blocked,
  origin: Origin,
): Destination? = when (state.blocker) {
  BackupBookBlocker.WebDavBookNotOpened -> {
    val webDav = state.origin as? BackupBookOrigin.WebDav
    val serverId = webDav?.serverId
    if (webDav != null && serverId != null) {
      Destination.WebDavBrowse(serverId, webDav.folderUrl)
    } else {
      // No configured server owns the id, so the folder has to be picked again.
      Destination.WebDavImport(origin)
    }
  }
  BackupBookBlocker.CloudAccountSignedOut,
  BackupBookBlocker.CloudFolderNotMapped,
  -> {
    val cloud = state.origin as? BackupBookOrigin.Cloud
    if (cloud != null) {
      Destination.CloudDriveSettings(cloud.providerId, origin)
    } else {
      Destination.CloudDrives(origin)
    }
  }
  BackupBookBlocker.CloudBookNotOpened -> {
    val cloud = state.origin as? BackupBookOrigin.Cloud
    val accountId = cloud?.accountId
    val entryId = cloud?.entryId
    if (cloud != null && accountId != null && entryId != null) {
      Destination.CloudDriveBrowse(accountId, origin, entryId, cloud.entryName)
    } else {
      Destination.CloudDrives(origin)
    }
  }
  BackupBookBlocker.LocalNotImported,
  BackupBookBlocker.OnlineSourceUnavailable,
  -> null
}
