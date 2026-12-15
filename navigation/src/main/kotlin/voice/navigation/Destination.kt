package voice.navigation

import android.content.Intent
import android.net.Uri
import androidx.navigation3.runtime.NavKey
import kotlinx.serialization.Serializable
import voice.core.common.serialization.UriSerializer
import voice.core.data.BookId
import voice.core.data.ChapterId

sealed interface Destination {

  @Serializable
  data class Playback(
    val bookId: BookId,
    @kotlinx.serialization.Transient val initialChapter: ChapterId? = null,
  ) : Compose {
    @kotlinx.serialization.Transient
    val preparation = initialChapter?.let { kotlinx.coroutines.CompletableDeferred<Boolean>() }

    override val trackingName: String get() = "Playback"
  }

  @Serializable
  data class Bookmarks(val bookId: BookId) : Compose {
    override val trackingName: String get() = "Bookmarks"
  }

  @Serializable
  data class CoverFromInternet(val bookId: BookId) : Compose {
    override val trackingName: String get() = "CoverFromInternet"
  }

  data class Website(val url: String) : Destination

  @Serializable
  data class EditCover(
    val bookId: BookId,
    val cover:
    @Serializable(with = UriSerializer::class)
    Uri,
  ) : Compose {
    override val trackingName: String get() = "EditCover"
  }

  data class Activity(val intent: Intent) : Destination

  @Serializable
  sealed interface Compose :
    Destination,
    NavKey {
    val trackingName: String
  }

  @Serializable
  data object Settings : Compose {
    override val trackingName: String get() = "Settings"
  }

  @Serializable
  data object SupportVoice : Compose {
    override val trackingName: String get() = "SupportVoice"
  }

  @Serializable
  data object DeveloperSettings : Compose {
    override val trackingName: String get() = "DeveloperSettings"
  }

  @Serializable
  data object PlayerSettings : Compose {
    override val trackingName: String get() = "PlayerSettings"
  }

  @Serializable
  data object DiscoverSettings : Compose {
    override val trackingName: String get() = "DiscoverSettings"
  }

  @Serializable
  data object BookOverview : Compose {
    override val trackingName: String get() = "BookOverview"
  }

  @Serializable
  data object OnboardingWelcome : Compose {
    override val trackingName: String get() = "OnboardingWelcome"
  }

  @Serializable
  data object OnboardingCompletion : Compose {
    override val trackingName: String get() = "OnboardingCompletion"
  }

  @Serializable
  data object OnboardingExplanation : Compose {
    override val trackingName: String get() = "OnboardingExplanation"
  }

  data object BatteryOptimization : Destination

  @Serializable
  data class AddContent(val origin: Origin) : Compose {
    override val trackingName: String = "AddContent"
  }

  @Serializable
  data class WebDavSettings(val origin: Origin) : Compose {
    override val trackingName: String = "WebDavSettings"
  }

  /** Picks the server folder to map onto the shelf for on-demand browsing. */
  @Serializable
  data class WebDavImport(val origin: Origin) : Compose {
    override val trackingName: String = "WebDavImport"
  }

  /** Backup folder, backing the shelf up and restoring it. */
  @Serializable
  data class WebDavBackup(val origin: Origin) : Compose {
    override val trackingName: String = "WebDavBackup"
  }

  @Serializable
  data class WebDavServers(val origin: Origin) : Compose {
    override val trackingName: String get() = "WebDavServers"
  }

  @Serializable
  data class WebDavBrowse(
    val serverId: String,
    val origin: Origin,
    val folderUrl: String? = null,
  ) : Compose {
    override val trackingName: String = "WebDavBrowse"
  }

  /** Picks the folder the shelf backup lives in. */
  @Serializable
  data class WebDavBackupFolder(val origin: Origin) : Compose {
    override val trackingName: String = "WebDavBackupFolder"
  }

  @Serializable
  data class CloudDrives(val origin: Origin) : Compose {
    override val trackingName: String = "CloudDrives"
  }

  @Serializable
  data class CloudDriveSettings(
    val providerId: String,
    val origin: Origin,
  ) : Compose {
    override val trackingName: String = "CloudDriveSettings"
  }

  @Serializable
  data class CloudDriveLogin(
    val providerId: String,
    val origin: Origin,
  ) : Compose {
    override val trackingName: String = "CloudDriveLogin"
  }

  @Serializable
  data class CloudDriveBrowse(
    val accountId: String,
    val origin: Origin,
    val folderId: String? = null,
    val folderName: String? = null,
  ) : Compose {
    override val trackingName: String = "CloudDriveBrowse"
  }

  @Serializable
  data object ExtensionSources : Compose {
    override val trackingName: String get() = "ExtensionSources"
  }

  @Serializable
  data object JdrExtensionSources : Compose {
    override val trackingName: String get() = "JdrExtensionSources"
  }

  /** WebView login page of one extension source, e.g. Ximalaya. */
  @Serializable
  data class ExtensionLogin(
    val sourceId: String,
    val origin: Origin,
  ) : Compose {
    override val trackingName: String = "ExtensionLogin"
  }

  @Serializable
  data object PodcastSources : Compose {
    override val trackingName: String get() = "PodcastSources"
  }
}
