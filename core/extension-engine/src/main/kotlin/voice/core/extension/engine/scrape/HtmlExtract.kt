package voice.core.extension.engine.scrape

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Host-side HTML scraping for sources whose site has no JSON API (PTCMS / CMS
 * style catalogs). Scripts declare *what* to pick, not *how* to walk the DOM:
 *
 * ```js
 * htmlSelect(html, {
 *   list: '.book-list li',
 *   base: 'https://site.com/',
 *   fields: { id: 'a@href', title: 'h3@text', cover: 'img@src' },
 * })
 * ```
 *
 * Selectors stay on this side because shipping a DOM across the JNI boundary
 * (and keeping its lifetime in sync with the JS heap) costs far more than the
 * declarative version, and scraping needs only "find elements, read attribute".
 */
public object HtmlExtract {

  /** Parsing a 40 MB page burns CPU and memory we would rather refuse than OOM. */
  private const val MAX_HTML_CHARS: Int = 8_000_000

  private val ABSOLUTE_ATTRIBUTES = setOf("href", "src", "data-src", "data-original", "poster")

  /**
   * @param listSelector CSS selector picking one element per row
   * @param baseUrl used to resolve relative links; blank keeps them as written
   * @param fields `"selector@attribute"`, `"@text"` for the element itself,
   *   or a bare selector (reads its text)
   * @return JSON array of objects, missing fields as empty strings
   */
  public fun select(
    html: String,
    listSelector: String,
    baseUrl: String?,
    fields: Map<String, String>,
  ): String {
    require(html.length <= MAX_HTML_CHARS) { "HTML 超过 $MAX_HTML_CHARS 字符上限" }
    val document = if (baseUrl.isNullOrBlank()) Jsoup.parse(html) else Jsoup.parse(html, baseUrl)
    val rows = buildJsonArray {
      document.select(listSelector).forEach { element ->
        add(
          buildJsonObject {
            fields.forEach { (key, expression) -> put(key, JsonPrimitive(read(element, expression))) }
          },
        )
      }
    }
    return rows.toString()
  }

  /** Whole-page visible text, for book descriptions that only exist in HTML. */
  public fun text(html: String): String {
    require(html.length <= MAX_HTML_CHARS) { "HTML 超过 $MAX_HTML_CHARS 字符上限" }
    return Jsoup.parse(html).text()
  }

  private fun read(
    element: Element,
    expression: String,
  ): String {
    val at = expression.lastIndexOf('@')
    val selector = if (at < 0) expression.trim() else expression.substring(0, at).trim()
    val attribute = if (at < 0) "text" else expression.substring(at + 1).trim().ifEmpty { "text" }
    val target = if (selector.isEmpty()) element else element.selectFirst(selector) ?: return ""
    return when (attribute) {
      "text" -> target.text()
      "ownText" -> target.ownText()
      "html" -> target.html()
      "outerHtml" -> target.outerHtml()
      else -> {
        val raw = target.attr(attribute)
        // Relative / protocol-relative links are useless to a player, so they are
        // resolved against the page URL whenever the caller supplied one.
        if (attribute in ABSOLUTE_ATTRIBUTES) target.absUrl(attribute).ifBlank { raw } else raw
      }
    }
  }
}
