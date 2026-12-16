package voice.features.webdav

import voice.core.data.backup.BackupBookBlocker
import voice.core.data.backup.BackupBookOrigin
import voice.core.webdav.WebDavRestoreBookState
import voice.navigation.Destination
import voice.navigation.Origin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RestoreBlockerDestinationTest {

  private val origin = Origin.Default

  @Test
  fun `a known webdav server opens its folder`() {
    val destination = destinationOf(
      BackupBookOrigin.WebDav("nas", serverId = "server-1", folderUrl = "https://nas.test/books/42"),
      BackupBookBlocker.WebDavBookNotOpened,
    )

    assertEquals(
      Destination.WebDavBrowse("server-1", "https://nas.test/books/42"),
      destination,
    )
  }

  @Test
  fun `an unknown webdav server falls back to picking a folder`() {
    val destination = destinationOf(
      BackupBookOrigin.WebDav(null, serverId = null, folderUrl = "https://nas.test/books/42"),
      BackupBookBlocker.WebDavBookNotOpened,
    )

    assertEquals(Destination.WebDavImport(origin), destination)
  }

  @Test
  fun `a signed out cloud account opens its provider settings`() {
    val destination = destinationOf(
      BackupBookOrigin.Cloud("quark", "夸克", null),
      BackupBookBlocker.CloudAccountSignedOut,
    )

    assertEquals(Destination.CloudDriveSettings("quark", origin), destination)
  }

  @Test
  fun `an unmapped cloud folder opens its provider settings`() {
    val destination = destinationOf(
      BackupBookOrigin.Cloud("quark", "夸克", null, accountId = "quark:u1"),
      BackupBookBlocker.CloudFolderNotMapped,
    )

    assertEquals(Destination.CloudDriveSettings("quark", origin), destination)
  }

  @Test
  fun `a mapped cloud folder opens the folder itself`() {
    val destination = destinationOf(
      BackupBookOrigin.Cloud(
        providerId = "quark",
        providerName = "夸克",
        accountName = "me",
        accountId = "quark:u1",
        entryId = "folder-9",
        entryName = "Audio",
      ),
      BackupBookBlocker.CloudBookNotOpened,
    )

    assertEquals(
      Destination.CloudDriveBrowse("quark:u1", origin, "folder-9", "Audio"),
      destination,
    )
  }

  @Test
  fun `a cloud book without a known account falls back to the provider list`() {
    val destination = destinationOf(
      BackupBookOrigin.Cloud("quark", "夸克", null),
      BackupBookBlocker.CloudBookNotOpened,
    )

    assertEquals(Destination.CloudDrives(origin), destination)
  }

  @Test
  fun `a local book has no screen to open`() {
    assertNull(destinationOf(BackupBookOrigin.Local, BackupBookBlocker.LocalNotImported))
  }

  @Test
  fun `an online source has no screen to open`() {
    assertNull(destinationOf(BackupBookOrigin.Online("source"), BackupBookBlocker.OnlineSourceUnavailable))
  }

  private fun destinationOf(
    bookOrigin: BackupBookOrigin,
    blocker: BackupBookBlocker,
  ): Destination? {
    return restoreBlockerDestination(WebDavRestoreBookState.Blocked(bookOrigin, blocker), origin)
  }
}
