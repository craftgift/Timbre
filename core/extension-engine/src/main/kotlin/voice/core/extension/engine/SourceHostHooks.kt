package voice.core.extension.engine

/**
 * Host capabilities a source script may call. Every field is optional: a
 * source created without hooks simply sees the corresponding global as
 * missing, and the prelude degrades to the pre-login behavior. This is what
 * keeps scripts written against older hosts working unchanged.
 */
public class SourceHostHooks(
  /** Shared cookie store, normally backed by the host's WebView session. */
  public val cookies: ((url: String) -> String)? = null,
  /** Persistent per-source setting; null when the key is unset. */
  public val getPref: ((key: String) -> String?)? = null,
  /** Stores a setting; a null [value] removes it. */
  public val setPref: ((key: String, value: String?) -> Unit)? = null,
)

/** What a source declared about itself when it called `registerSource`. */
public data class SourceProfile(
  public val id: String,
  /** Page the host opens in its WebView when the user taps "log in". */
  public val loginUrl: String? = null,
  public val loginDesktop: Boolean = false,
  /**
   * Alternative login page for the same account, offered as a second tab in
   * the login screen. Sites that block their mobile page (an "open in app"
   * overlay covering the form) usually still serve a usable desktop page.
   */
  public val loginAltUrl: String? = null,
  /** Whether the script implements `checkLogin()` to confirm the session. */
  public val canCheckLogin: Boolean = false,
) {
  /** True only when the host can both open a login page and verify it. */
  public val supportsLogin: Boolean
    get() = !loginUrl.isNullOrBlank() && canCheckLogin
}
