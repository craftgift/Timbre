package voice.core.online

import dev.zacsweers.metro.Qualifier
import kotlinx.serialization.Serializable

/**
 * User configurable prefetch behavior for online books. Online sources are
 * frequently rate limited, so every source api call the player spends ahead
 * of the chapter the user actually listens to is configurable here:
 *
 * - [enabled]: master switch; off means a chapter is fetched only when it plays.
 * - [triggerPercent]: a chapter starts caching the next ones once it has played
 *   this much of itself - late enough that the download is not wasted on a
 *   chapter the user may never reach, early enough to finish before it ends.
 * - [chapterCount]: how many chapters after the current one may be cached.
 * - [intervalSeconds]: pause between two chapter downloads of the same chain,
 *   so a rate limited source gets room to breathe.
 * - [wifiOnly]: never spend mobile data on automatic caching.
 * - [maxCacheMb]: how much space the automatically cached chapters may take;
 *   once the cache exceeds it, the oldest half is dropped.
 * - [cacheLimitEnabled]: off means the prefetch never deletes anything, so it
 *   is unbounded and can fill the storage.
 *
 * Local and WebDav books never see these settings: their data costs no source
 * api calls.
 */
@Serializable
public data class OnlinePreloadSettings(
  val enabled: Boolean = true,
  val triggerPercent: Int = DEFAULT_TRIGGER_PERCENT,
  val chapterCount: Int = 1,
  val intervalSeconds: Int = 120,
  val wifiOnly: Boolean = false,
  val maxCacheMb: Int = DEFAULT_MAX_CACHE_MB,
  val cacheLimitEnabled: Boolean = true,
) {
  public companion object {
    public val Default: OnlinePreloadSettings = OnlinePreloadSettings()

    public const val MIN_TRIGGER_PERCENT: Int = 50
    public const val MAX_TRIGGER_PERCENT: Int = 95
    public const val TRIGGER_PERCENT_STEP: Int = 5
    private const val DEFAULT_TRIGGER_PERCENT: Int = 70

    public const val MIN_CHAPTER_COUNT: Int = 1
    public const val MAX_CHAPTER_COUNT: Int = 2

    public const val MIN_INTERVAL_SECONDS: Int = 1
    public const val MAX_INTERVAL_SECONDS: Int = 600

    public const val MIN_MAX_CACHE_MB: Int = 50
    public const val MAX_MAX_CACHE_MB: Int = 1_000
    public const val MAX_CACHE_STEP_MB: Int = 50
    public const val DEFAULT_MAX_CACHE_MB: Int = 50

    public fun coerce(settings: OnlinePreloadSettings): OnlinePreloadSettings = settings.copy(
      triggerPercent = snap(
        settings.triggerPercent.coerceIn(MIN_TRIGGER_PERCENT, MAX_TRIGGER_PERCENT),
        TRIGGER_PERCENT_STEP,
      ),
      chapterCount = settings.chapterCount.coerceIn(MIN_CHAPTER_COUNT, MAX_CHAPTER_COUNT),
      intervalSeconds = settings.intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS),
      maxCacheMb = snap(
        settings.maxCacheMb.coerceIn(MIN_MAX_CACHE_MB, MAX_MAX_CACHE_MB),
        MAX_CACHE_STEP_MB,
      ),
    )

    /** Rounds to the nearest [step] so a free dragging slider stays tidy. */
    private fun snap(
      value: Int,
      step: Int,
    ): Int {
      return ((value + step / 2) / step) * step
    }
  }
}

/** DataStore holding the [OnlinePreloadSettings]. */
@Qualifier
public annotation class OnlinePreloadSettingsStore
