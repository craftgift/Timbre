package voice.app

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import kotlin.test.assertTrue

class NetworkAssetsDeviceTest {
  @Test
  fun cloudDomainValidationTableIsPackagedInTargetApp() {
    val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
    assets.open("PublicSuffixDatabase.list").use { assertTrue(it.read() != -1) }
  }
}
