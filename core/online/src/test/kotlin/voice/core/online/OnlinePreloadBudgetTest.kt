package voice.core.online

import org.junit.Test
import kotlin.test.assertEquals

class OnlinePreloadBudgetTest {

  @Test
  fun `a limited prefetch uses the configured megabytes`() {
    val settings = OnlinePreloadSettings(maxCacheMb = 500)

    assertEquals(500L * 1024L * 1024L, effectiveBudgetBytes(settings))
  }

  @Test
  fun `an unlimited prefetch has no budget`() {
    val settings = OnlinePreloadSettings(maxCacheMb = 200, cacheLimitEnabled = false)

    assertEquals(Long.MAX_VALUE, effectiveBudgetBytes(settings))
  }

  @Test
  fun `coercing keeps the limit switch`() {
    val settings = OnlinePreloadSettings.coerce(OnlinePreloadSettings(cacheLimitEnabled = false))

    assertEquals(false, settings.cacheLimitEnabled)
  }

  @Test
  fun `defaults allow mobile data and cap prefetch at 50 MB`() {
    val settings = OnlinePreloadSettings.Default

    assertEquals(false, settings.wifiOnly)
    assertEquals(50, settings.maxCacheMb)
    assertEquals(50, OnlinePreloadSettings.MIN_MAX_CACHE_MB)
    assertEquals(1_000, OnlinePreloadSettings.MAX_MAX_CACHE_MB)
  }

  @Test
  fun `coercing clamps the prefetch cap to its 50 MB to 1 GB range`() {
    val low = OnlinePreloadSettings.coerce(OnlinePreloadSettings(maxCacheMb = 10))
    val high = OnlinePreloadSettings.coerce(OnlinePreloadSettings(maxCacheMb = 5_000))

    assertEquals(50, low.maxCacheMb)
    assertEquals(1_000, high.maxCacheMb)
  }
}
