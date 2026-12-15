package voice.core.extension.engine.scrape

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A PTCMS-style list page, the shape this bridge was built for. */
class HtmlExtractTest {

  private val page = """
    <!doctype html><html><head><title>分类</title></head><body>
      <div class="book-list">
        <li>
          <a href="/book/1"><h3>书名甲</h3></a>
          <img src="//cdn.example.com/a.jpg">
          <span class="author">作者甲</span>
        </li>
        <li>
          <a href="https://other.example.net/book/2"><h3>书名乙</h3></a>
          <img data-src="/covers/b.jpg">
          <span class="author">作者乙</span>
        </li>
        <li><a href="/book/3"><h3>书名丙</h3></a></li>
      </div>
      <div class="pager">共 3 页</div>
    </body></html>
  """.trimIndent()

  private fun parse(json: String): JsonArray = Json.parseToJsonElement(json) as JsonArray

  private fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

  @Test
  fun selectsEveryRowAndResolvesLinks() {
    val rows = parse(
      HtmlExtract.select(
        page,
        ".book-list li",
        "https://site.example.com/category/1",
        mapOf("id" to "a@href", "title" to "h3@text", "author" to ".author@text"),
      ),
    )
    assertEquals(3, rows.size)

    val first = rows[0] as JsonObject
    assertEquals("https://site.example.com/book/1", first.string("id"))
    assertEquals("书名甲", first.string("title"))
    assertEquals("作者甲", first.string("author"))

    // Already-absolute links stay untouched.
    val second = rows[1] as JsonObject
    assertEquals("https://other.example.net/book/2", second.string("id"))

    // Missing child elements degrade to an empty string, never to a crash.
    val third = rows[2] as JsonObject
    assertEquals("", third.string("author"))
  }

  @Test
  fun protocolRelativeAndLazyAttributesBecomeAbsolute() {
    val rows = parse(
      HtmlExtract.select(
        page,
        ".book-list li",
        "https://site.example.com/",
        mapOf("cover" to "img@src", "lazy" to "img@data-src"),
      ),
    )
    assertEquals("https://cdn.example.com/a.jpg", (rows[0] as JsonObject).string("cover"))
    assertEquals("https://site.example.com/covers/b.jpg", (rows[1] as JsonObject).string("lazy"))
  }

  /** `"@text"` reads the row element itself; a bare selector reads its text. */
  @Test
  fun elementItselfAndBareSelector() {
    val rows = parse(
      HtmlExtract.select(page, ".pager", "https://site.example.com/", mapOf("all" to "@text")),
    )
    assertEquals("共 3 页", (rows[0] as JsonObject).string("all"))

    val rows2 = parse(
      HtmlExtract.select(page, ".book-list li", null, mapOf("t" to "h3")),
    )
    assertEquals("书名甲", (rows2[0] as JsonObject).string("t"))
  }

  @Test
  fun textStripsMarkup() {
    val text = HtmlExtract.text("<p>第一段</p><p>第二段 <b>加粗</b></p>")
    assertTrue(text.contains("第一段"), text)
    assertTrue(text.contains("加粗"), text)
    assertTrue(!text.contains("<"), text)
  }

  @Test
  fun htmlIsParsedWithHtmlEntities() {
    val rows = parse(
      HtmlExtract.select(
        "<ul><li><a href='/b?a=1&amp;b=2'>书名 &amp; 副标题</a></li></ul>",
        "li",
        "https://s.example.com/",
        mapOf("t" to "a@text", "u" to "a@href"),
      ),
    )
    val row = rows[0] as JsonObject
    assertEquals("书名 & 副标题", row.string("t"))
    assertEquals("https://s.example.com/b?a=1&b=2", row.string("u"))
  }
}
