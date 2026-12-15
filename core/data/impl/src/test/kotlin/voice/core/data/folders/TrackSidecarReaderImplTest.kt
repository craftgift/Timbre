package voice.core.data.folders

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrackSidecarReaderImplTest {
  @Test
  fun boundsStreamsWithoutTrustingTheReportedLength() = runTest {
    val limit = 512 * 1024
    val input = ByteArray(limit + 20).inputStream()
    assertNull(input.readBounded(limit))
    assertEquals(19, input.available())
    val exact = ByteArray(limit) { 1 }
    assertContentEquals(exact, exact.inputStream().readBounded(limit))
    assertNull(byteArrayOf().inputStream().readBounded(limit))
  }
}
