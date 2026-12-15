package voice.features.cloudDrive

import kotlin.test.Test
import kotlin.test.assertEquals

class BaiduLoginScaleTest {
  @Test
  fun `desktop dialog fits narrow view without rounding up`() {
    assertEquals(118, baiduLoginScale(900, 2f))
    assertEquals(94, baiduLoginScale(720, 3f))
  }

  @Test
  fun `wide view keeps native scale`() {
    assertEquals(200, baiduLoginScale(1800, 2f))
  }
}
