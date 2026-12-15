package voice.core.webdav

import androidx.core.net.toUri
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.IOException
import java.io.Reader
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Decodes one percent-encoded URL path segment for display.
 *
 * [URLDecoder] implements `application/x-www-form-urlencoded`, where `+` means a
 * space. A `+` inside a URL path is a literal character, so it is escaped first;
 * otherwise a folder named `Book+Notes` would be shown as `Book Notes`.
 */
public fun decodeWebDavPathSegment(value: String): String {
  return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }
    .getOrDefault(value)
}

/**
 * Parses the `207 Multi-Status` body of a WebDAV PROPFIND request.
 *
 * [baseUrl] is the url the request was made against, [rootUrl] is the origin
 * `scheme://host[:port]`. Hrefs in the response are either absolute paths from
 * the server root, relative to the request url, or full urls.
 */
internal object MultiStatusParser {

  fun parse(
    reader: Reader,
    baseUrl: String,
    rootUrl: String,
    skipSelf: Boolean = true,
    allowUnnamedRoot: Boolean = false,
  ): List<WebDavResource> {
    val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }.newPullParser()
    parser.setInput(reader)
    if (parser.nextTag() != XmlPullParser.START_TAG || parser.name != "multistatus" || parser.namespace != DAV_NAMESPACE) {
      throw IOException("An invalid DAV multistatus was returned for $baseUrl")
    }
    val resources = mutableListOf<WebDavResource>()
    var event = parser.eventType
    while (event != XmlPullParser.END_DOCUMENT) {
      if (event == XmlPullParser.START_TAG && parser.name == "response" && parser.namespace == DAV_NAMESPACE) {
        readResponse(parser, baseUrl, rootUrl, skipSelf, allowUnnamedRoot)?.let(resources::add)
      }
      event = parser.next()
    }
    return resources
  }

  private fun readResponse(
    parser: XmlPullParser,
    baseUrl: String,
    rootUrl: String,
    skipSelf: Boolean,
    allowUnnamedRoot: Boolean,
  ): WebDavResource? {
    val depth = parser.depth
    var href: String? = null
    var status: Int? = null
    val propstats = mutableListOf<Propstat>()
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      if (parser.eventType == XmlPullParser.START_TAG && parser.depth == depth + 1 && parser.namespace == DAV_NAMESPACE) {
        when (parser.name) {
          "href" -> href = parser.nextText()
          "status" -> status = readStatus(parser, baseUrl)
          "propstat" -> propstats += readPropstat(parser, baseUrl)
        }
      } else if (parser.eventType == XmlPullParser.END_TAG && parser.depth == depth) {
        break
      }
    }
    status?.takeIf { it !in 200..299 }?.let { throw WebDavException.Http(it, baseUrl) }
    // Status-less legacy metadata remains browsable but cannot authorize a destructive operation.
    val available = propstats.filter { it.status == null || it.status in 200..299 }
    if (propstats.isNotEmpty() && available.isEmpty()) {
      throw WebDavException.Http(propstats.first().status!!, baseUrl)
    }
    val properties = Properties()
    available.forEach { properties.merge(it.properties) }
    val verified = propstats.filter { it.status in 200..299 }
    val regularFile = verified.any { it.properties.resourceType == ResourceType.RegularFile } &&
      available.all { it.properties.resourceType == null || it.properties.resourceType == ResourceType.RegularFile }
    return buildResource(
      href = href ?: throw IOException("A DAV response is missing its href for $baseUrl"),
      baseUrl = baseUrl,
      rootUrl = rootUrl,
      properties = properties,
      entityTag = verified.mapNotNull { it.properties.entityTag }.lastOrNull(),
      isRegularFile = regularFile,
      skipSelf = skipSelf,
      allowUnnamedRoot = allowUnnamedRoot,
    )
  }

  private fun readPropstat(
    parser: XmlPullParser,
    baseUrl: String,
  ): Propstat {
    val depth = parser.depth
    var propDepth = -1
    var status: Int? = null
    val properties = Properties()
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      when (parser.eventType) {
        XmlPullParser.START_TAG -> {
          if (parser.depth == depth + 1 && parser.name == "status" && parser.namespace == DAV_NAMESPACE) {
            status = readStatus(parser, baseUrl)
          } else if (parser.depth == depth + 1 && parser.name == "prop" && parser.namespace == DAV_NAMESPACE) {
            propDepth = parser.depth
          } else if (propDepth >= 0 && parser.depth == propDepth + 1 && parser.namespace == DAV_NAMESPACE) {
            when (parser.name) {
              "displayname" -> properties.displayName = parser.nextText()
              "getcontentlength" -> properties.contentLength = parser.nextText().toLongOrNull()
              "getlastmodified" -> properties.lastModified = parseDate(parser.nextText())
              "getetag" -> properties.entityTag = parser.nextText().trim().takeIf { it.isNotEmpty() }
              "resourcetype" -> properties.resourceType = mergeTypes(properties.resourceType, readResourceType(parser))
            }
          }
        }
        XmlPullParser.END_TAG -> {
          if (parser.depth == depth) return Propstat(status, properties)
          if (parser.depth == propDepth) propDepth = -1
        }
      }
    }
    throw IOException("An incomplete DAV propstat was returned for $baseUrl")
  }

  private fun readResourceType(parser: XmlPullParser): ResourceType {
    val depth = parser.depth
    var type = ResourceType.RegularFile
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      when (parser.eventType) {
        XmlPullParser.START_TAG -> {
          val child = if (parser.name == "collection" && parser.namespace == DAV_NAMESPACE) {
            ResourceType.Collection
          } else {
            ResourceType.Other
          }
          type = mergeTypes(type, child)
        }
        XmlPullParser.TEXT -> if (!parser.text.isNullOrBlank()) type = mergeTypes(type, ResourceType.Other)
        XmlPullParser.END_TAG -> if (parser.depth == depth) return type
      }
    }
    throw IOException("An incomplete DAV resourcetype was returned")
  }

  private fun readStatus(
    parser: XmlPullParser,
    baseUrl: String,
  ): Int {
    val status = DAV_STATUS.matchEntire(parser.nextText().trim())
      ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 100..599 }
    return status ?: throw IOException("An invalid DAV status was returned for $baseUrl")
  }

  private fun buildResource(
    href: String,
    baseUrl: String,
    rootUrl: String,
    properties: Properties,
    entityTag: String?,
    isRegularFile: Boolean,
    skipSelf: Boolean,
    allowUnnamedRoot: Boolean,
  ): WebDavResource? {
    val url = hrefToUrl(href, baseUrl, rootUrl) ?: return null
    // Status validation precedes skipping self: an inaccessible root is not an empty directory.
    if (skipSelf && url == baseUrl.trimEnd('/') + "/") return null
    val name = properties.displayName?.takeIf { it.isNotBlank() }
      ?: decode(href).trimEnd('/').substringAfterLast('/').ifEmpty {
        if (allowUnnamedRoot && url == "$rootUrl/") "/" else return null
      }
    val isDirectory = properties.resourceType == ResourceType.Collection || href.endsWith("/")
    return WebDavResource(
      url = url,
      name = name,
      isDirectory = isDirectory,
      contentLength = properties.contentLength ?: -1L,
      lastModified = properties.lastModified ?: 0L,
      entityTag = entityTag,
      isRegularFile = isRegularFile && !isDirectory,
    )
  }

  private class Properties {
    var displayName: String? = null
    var contentLength: Long? = null
    var lastModified: Long? = null
    var resourceType: ResourceType? = null
    var entityTag: String? = null

    fun merge(other: Properties) {
      other.displayName?.let { displayName = it }
      other.contentLength?.let { contentLength = it }
      other.lastModified?.let { lastModified = it }
      other.resourceType?.let { resourceType = mergeTypes(resourceType, it) }
    }
  }

  private class Propstat(
    val status: Int?,
    val properties: Properties,
  )

  private enum class ResourceType { RegularFile, Collection, Other }

  private fun mergeTypes(
    first: ResourceType?,
    second: ResourceType,
  ): ResourceType {
    return when {
      first == null || first == second -> second
      first == ResourceType.Collection || second == ResourceType.Collection -> ResourceType.Collection
      else -> ResourceType.Other
    }
  }

  private fun hrefToUrl(
    href: String,
    baseUrl: String,
    rootUrl: String,
  ): String? {
    val trimmed = href.trim()
    if (trimmed.isEmpty()) return null
    return when {
      trimmed.startsWith("http://") || trimmed.startsWith("https://") -> {
        val path = trimmed.toUri().encodedPath ?: return null
        rootUrl + path
      }
      trimmed.startsWith("/") -> rootUrl + trimmed
      else -> baseUrl.trimEnd('/') + "/" + trimmed
    }
  }

  private fun decode(value: String): String = decodeWebDavPathSegment(value)

  private fun parseDate(value: String): Long {
    val trimmed = value.trim()
    for (pattern in DATE_PATTERNS) {
      // Non-lenient: "2020-13-45" must fail instead of rolling over into a
      // different day, which would show a wrong backup time.
      val format = SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
        isLenient = false
      }
      val parsed = runCatching { format.parse(trimmed) }.getOrNull()
      if (parsed != null) return parsed.time
    }
    return 0L
  }

  private const val DAV_NAMESPACE = "DAV:"
  private val DAV_STATUS = Regex("HTTP/\\d+(?:\\.\\d+)?\\s+(\\d{3})(?:\\s+.*)?")
}

private val DATE_PATTERNS = listOf(
  "EEE, dd MMM yyyy HH:mm:ss zzz",
  "yyyy-MM-dd'T'HH:mm:ss'Z'",
  "yyyy-MM-dd HH:mm:ss",
)
