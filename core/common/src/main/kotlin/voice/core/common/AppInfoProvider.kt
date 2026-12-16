package voice.core.common

interface AppInfoProvider {
  val versionName: String

  /**
   * The package's lastUpdateTime in milliseconds. It changes on every install
   * or update, including reinstalling the same version over an existing one,
   * so it can tell "a new build was installed" apart from "the app reopened".
   */
  val installStamp: Long

  val analyticsIncluded: Boolean

  val supportDevelopmentIncluded: Boolean
}
