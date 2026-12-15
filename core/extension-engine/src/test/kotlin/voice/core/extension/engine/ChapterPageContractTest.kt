package voice.core.extension.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ChapterPageContractTest {
  @Test
  fun optionalTrackFieldsKeepLegacyExtrasAndDoNotUseStationArtwork() {
    val chapters = SourceContract.parseChapters(
      """[{"id":"a","title":"A","artist":"Singer","anchor":"Alias","cover":"https://cdn.example/a.jpg"},
         {"id":"b","title":"B","bookImage":"station.jpg"}]""",
    )
    assertEquals("Singer", chapters[0].artist)
    assertEquals("https://cdn.example/a.jpg", chapters[0].cover)
    assertEquals("\"Alias\"", chapters[0].extra["anchor"].toString())
    assertEquals("", chapters[1].artist)
    assertEquals("", chapters[1].cover)
  }

  @Test
  fun parsesCursorAndAbsoluteFallbackOrder() {
    val page = SourceContract.parseChapterPage(
      """{"items":[{"id":"x","title":"Track"}],"nextCursor":"opaque"}""",
      30,
      30,
    )
    assertEquals(31, page.items.single().order)
    assertEquals("opaque", page.nextCursor)
    assertEquals(false, page.isStream)
    assertEquals(true, SourceContract.parseChapterPage("""{"items":[],"isStream":true}""", 30).isStream)
    assertNull(SourceContract.parseChapterPage("""{"items":[],"nextCursor":null}""", 30).nextCursor)
  }

  @Test
  fun singleItemBatchesPreserveCursorEndAndAbsoluteOrder() {
    val first = SourceContract.parseChapterPage(
      """{"items":[{"id":"first","title":"First"}],"nextCursor":"opaque","isStream":true}""",
      1,
    )
    assertEquals("opaque", first.nextCursor)
    assertEquals(1, first.items.single().order)
    val last = SourceContract.parseChapterPage(
      """{"items":[{"id":"last","title":"Last"}],"nextCursor":null}""",
      1,
      1,
    )
    assertEquals(2, last.items.single().order)
    assertNull(last.nextCursor)
    assertFailsWith<SourceContractException> {
      SourceContract.parseChapterPage("""{"items":[{"id":"a","title":"A"},{"id":"b","title":"B"}]}""", 1)
    }
  }

  @Test
  fun rejectsLegacyArrayAndOversizedBatch() {
    assertFailsWith<SourceContractException> { SourceContract.parseChapterPage("[]", 30) }
    assertFailsWith<SourceContractException> { SourceContract.parseChapterPage("""{"items":[],"isStream":"true"}""", 30) }
    assertFailsWith<SourceContractException> {
      SourceContract.parseChapterPage("""{"items":[{"id":"x","title":"Track"}]}""", 0)
    }
  }
}
