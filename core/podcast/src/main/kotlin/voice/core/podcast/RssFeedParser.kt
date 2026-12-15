package voice.core.podcast

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import javax.xml.parsers.SAXParserFactory

public object RssFeedParser {

  private const val ITUNES_NS = "http://www.itunes.com/dtds/podcast-1.0.dtd"
  private const val CONTENT_NS = "http://purl.org/rss/1.0/modules/content/"
  private const val ATOM_NS = "http://www.w3.org/2005/Atom"
  private const val MEDIA_NS = "http://search.yahoo.com/mrss/"
  private const val DC_NS = "http://purl.org/dc/elements/1.1/"
  private const val PODCAST_NS = "http://podcastindex.org/namespace/1.0"

  private val bareAmpersandRegex = Regex("""&(?!(amp|lt|gt|quot|apos|#\d+|#x[0-9a-fA-F]+);)""")
  private val audioExtensions = setOf(
    "mp3", "m4a", "m4b", "aac", "ogg", "oga", "opus", "wav", "flac", "wma", "m3u8", "mp4",
  )

  public fun parseFeed(
    feedUrl: String,
    xml: String,
    nowMillis: Long = System.currentTimeMillis(),
  ): ParsedPodcastFeed {
    val normalizedUrl = PodcastIds.normalizeFeedUrl(feedUrl)
    val handler = FeedSaxHandler(normalizedUrl, nowMillis)
    parseSax(xml, handler)
    return handler.buildResult()
  }

  public fun parseOpml(xml: String): List<OpmlOutline> {
    val handler = OpmlSaxHandler()
    parseSax(xml, handler)
    return handler.outlines
  }

  private fun parseSax(
    xml: String,
    handler: DefaultHandler,
  ) {
    val cleaned = xml.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    if (cleaned.isEmpty()) {
      throw PodcastException("订阅源内容为空，无法解析")
    }
    val factory = SAXParserFactory.newInstance().apply {
      isNamespaceAware = true
      try {
        isValidating = false
      } catch (_: Exception) {}
      try {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
      } catch (_: Exception) {}
      try {
        setFeature("http://xml.org/sax/features/external-general-entities", false)
      } catch (_: Exception) {}
      try {
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
      } catch (_: Exception) {}
      try {
        setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
      } catch (_: Exception) {}
      // Android's Expat SAXParserFactory throws UnsupportedOperationException for setXIncludeAware.
      try {
        isXIncludeAware = false
      } catch (_: UnsupportedOperationException) {} catch (_: Exception) {}
    }
    try {
      factory.newSAXParser().parse(InputSource(StringReader(cleaned)), handler)
    } catch (e: PodcastException) {
      throw e
    } catch (firstError: SAXException) {
      (firstError.cause as? PodcastException)?.let { throw it }
      val sanitized = bareAmpersandRegex.replace(cleaned, "&amp;")
      try {
        // Retry cleanly with a reset handler only when sanitized text differs.
        if (sanitized != cleaned && handler is ResettableHandler) {
          handler.reset()
          factory.newSAXParser().parse(InputSource(StringReader(sanitized)), handler)
        } else {
          throw PodcastException("无法解析 XML 内容：${firstError.message}", firstError)
        }
      } catch (e: PodcastException) {
        throw e
      } catch (retryError: Exception) {
        (retryError.cause as? PodcastException)?.let { throw it }
        throw PodcastException("无法解析 XML 内容：${retryError.message}", retryError)
      }
    } catch (e: Exception) {
      (e.cause as? PodcastException)?.let { throw it }
      throw PodcastException("无法解析 XML 内容：${e.message}", e)
    }
  }

  private interface ResettableHandler {
    fun reset()
  }

  private enum class FeedMode {
    RSS,
    ATOM,
  }

  private enum class TextField {
    CHANNEL_TITLE,
    CHANNEL_LINK,
    CHANNEL_LANGUAGE,
    CHANNEL_DESC,
    CHANNEL_ITUNES_SUMMARY,
    CHANNEL_ITUNES_SUBTITLE,
    CHANNEL_ITUNES_AUTHOR,
    CHANNEL_MANAGING_EDITOR,
    CHANNEL_DC_CREATOR,
    CHANNEL_IMAGE_URL,
    CHANNEL_OWNER_NAME,
    ATOM_TITLE,
    ATOM_SUBTITLE,
    ATOM_ITUNES_SUMMARY,
    ATOM_AUTHOR_NAME,
    ATOM_ITUNES_AUTHOR,
    ATOM_LOGO,
    ATOM_ICON,
    ITEM_GUID,
    ITEM_ITUNES_TITLE,
    ITEM_TITLE,
    ITEM_CONTENT_ENCODED,
    ITEM_DESC,
    ITEM_ITUNES_SUMMARY,
    ITEM_ITUNES_SUBTITLE,
    ITEM_PUB_DATE,
    ITEM_DC_DATE,
    ITEM_ITUNES_DURATION,
    ITEM_LINK,
    ITEM_ITUNES_AUTHOR,
    ITEM_DC_CREATOR,
    ITEM_AUTHOR,
    ENTRY_ID,
    ENTRY_TITLE,
    ENTRY_CONTENT,
    ENTRY_SUMMARY,
    ENTRY_ITUNES_SUMMARY,
    ENTRY_PUBLISHED,
    ENTRY_UPDATED,
    ENTRY_ITUNES_DURATION,
    ENTRY_AUTHOR_NAME,
  }

  private class ItemDraft {
    var primaryEnclosureUrl: String? = null
    var primaryEnclosureType: String = ""
    var primaryEnclosureLength: Long = 0L
    var atomEnclosureUrl: String? = null
    var atomEnclosureType: String = ""
    var atomEnclosureLength: Long = 0L

    var guid: String = ""
    var itunesTitle: String = ""
    var title: String = ""
    var contentEncoded: String = ""
    var description: String = ""
    var itunesSummary: String = ""
    var itunesSubtitle: String = ""
    var pubDate: String = ""
    var dcDate: String = ""
    var itunesDuration: String = ""
    var itunesImageHref: String = ""
    var mediaThumbnailUrl: String = ""
    var link: String = ""
    var alternateLink: String = ""
    var itunesAuthor: String = ""
    var dcCreator: String = ""
    var author: String = ""
    var atomPublished: String = ""
    var atomUpdated: String = ""
    var transcriptUrl: String = ""
    private var transcriptScore: Int = 0

    fun clear() {
      primaryEnclosureUrl = null
      primaryEnclosureType = ""
      primaryEnclosureLength = 0L
      atomEnclosureUrl = null
      atomEnclosureType = ""
      atomEnclosureLength = 0L
      guid = ""
      itunesTitle = ""
      title = ""
      contentEncoded = ""
      description = ""
      itunesSummary = ""
      itunesSubtitle = ""
      pubDate = ""
      dcDate = ""
      itunesDuration = ""
      itunesImageHref = ""
      mediaThumbnailUrl = ""
      link = ""
      alternateLink = ""
      itunesAuthor = ""
      dcCreator = ""
      author = ""
      atomPublished = ""
      atomUpdated = ""
      transcriptUrl = ""
      transcriptScore = 0
    }

    fun considerTranscript(
      url: String,
      type: String,
    ) {
      if (url.isEmpty()) return
      // Prefer VTT over SRT when an episode ships both; the app can only
      // render one of them anyway.
      val score = transcriptPreference(url, type)
      if (score > transcriptScore) {
        transcriptScore = score
        transcriptUrl = url
      }
    }
  }

  private class FeedSaxHandler(
    private val feedUrl: String,
    private val nowMillis: Long,
  ) : DefaultHandler(),
    ResettableHandler {

    private var mode: FeedMode? = null
    private var depth = 0

    // Active leaf/block text capture
    private var captureDepth = -1
    private var captureField: TextField? = null
    private val textBuf = StringBuilder(512)

    // Channel / feed metadata
    private var channelDepth = -1
    private var channelChildDepth = 2
    private var inChannelImage = false
    private var inChannelOwner = false
    private var inAtomAuthor = false

    private var channelTitle = ""
    private var channelLink = ""
    private var channelLanguage = ""
    private var channelDesc = ""
    private var channelItunesSummary = ""
    private var channelItunesSubtitle = ""
    private var channelItunesAuthor = ""
    private var channelManagingEditor = ""
    private var channelOwnerName = ""
    private var channelDcCreator = ""
    private var channelItunesImage = ""
    private var channelImageUrl = ""

    private var atomTitle = ""
    private var atomSubtitle = ""
    private var atomItunesSummary = ""
    private var atomAuthorName = ""
    private var atomItunesAuthor = ""
    private var atomItunesImage = ""
    private var atomLogo = ""
    private var atomIcon = ""
    private var atomLink = ""

    // Item / entry state
    private var inItem = false
    private var itemDepth = -1
    private var inEntryAuthor = false
    private val draft = ItemDraft()
    private val seenEpisodeIds = HashSet<String>(64)
    private val episodes = ArrayList<PodcastEpisode>(64)

    override fun reset() {
      mode = null
      depth = 0
      captureDepth = -1
      captureField = null
      textBuf.setLength(0)
      channelDepth = -1
      channelChildDepth = 2
      inChannelImage = false
      inChannelOwner = false
      inAtomAuthor = false
      channelTitle = ""
      channelLink = ""
      channelLanguage = ""
      channelDesc = ""
      channelItunesSummary = ""
      channelItunesSubtitle = ""
      channelItunesAuthor = ""
      channelManagingEditor = ""
      channelOwnerName = ""
      channelDcCreator = ""
      channelItunesImage = ""
      channelImageUrl = ""
      atomTitle = ""
      atomSubtitle = ""
      atomItunesSummary = ""
      atomAuthorName = ""
      atomItunesAuthor = ""
      atomItunesImage = ""
      atomLogo = ""
      atomIcon = ""
      atomLink = ""
      inItem = false
      itemDepth = -1
      inEntryAuthor = false
      draft.clear()
      seenEpisodeIds.clear()
      episodes.clear()
    }

    override fun startElement(
      uri: String?,
      localName: String?,
      qName: String?,
      attributes: Attributes,
    ) {
      depth++
      val local = resolveLocalName(localName, qName)
      val ns = uri.orEmpty()

      if (depth == 1) {
        mode = when (local.lowercase()) {
          "rss", "rdf" -> FeedMode.RSS
          "feed" -> FeedMode.ATOM
          else -> throw PodcastException("不是有效的 RSS 或 Atom 播客订阅源")
        }
        return
      }

      when (mode) {
        FeedMode.RSS -> startRssElement(local, ns, attributes)
        FeedMode.ATOM -> startAtomElement(local, ns, attributes)
        null -> Unit
      }
    }

    private fun startRssElement(
      local: String,
      ns: String,
      attributes: Attributes,
    ) {
      if (captureDepth >= 0) return

      if (!inItem) {
        if (channelDepth < 0 && depth == 2 && local.equals("channel", ignoreCase = true)) {
          channelDepth = depth
          channelChildDepth = depth + 1
          return
        }
        val expectedItemParent = (channelDepth < 0 && depth == 2) || depth == channelChildDepth
        if (expectedItemParent && local.equals("item", ignoreCase = true)) {
          inItem = true
          itemDepth = depth
          draft.clear()
          return
        }
        if (depth == channelChildDepth) {
          when {
            local.equals("image", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && ns.isNotEmpty() -> {
              if (channelItunesImage.isEmpty()) {
                channelItunesImage = attrIgnoreCase(attributes, "href")?.trim().orEmpty()
              }
            }
            local.equals("image", ignoreCase = true) -> inChannelImage = true
            local.equals("owner", ignoreCase = true) && nsMatches(ns, ITUNES_NS) -> inChannelOwner = true
            local.equals("title", ignoreCase = true) && channelTitle.isEmpty() -> startCapture(TextField.CHANNEL_TITLE)
            local.equals("link", ignoreCase = true) && channelLink.isEmpty() -> startCapture(TextField.CHANNEL_LINK)
            local.equals("language", ignoreCase = true) && channelLanguage.isEmpty() -> startCapture(TextField.CHANNEL_LANGUAGE)
            local.equals("description", ignoreCase = true) && channelDesc.isEmpty() -> startCapture(TextField.CHANNEL_DESC)
            local.equals("summary", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && channelItunesSummary.isEmpty() -> {
              startCapture(TextField.CHANNEL_ITUNES_SUMMARY)
            }
            local.equals("subtitle", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && channelItunesSubtitle.isEmpty() -> {
              startCapture(TextField.CHANNEL_ITUNES_SUBTITLE)
            }
            local.equals("author", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && ns.isNotEmpty() && channelItunesAuthor.isEmpty() -> {
              startCapture(TextField.CHANNEL_ITUNES_AUTHOR)
            }
            local.equals("managingEditor", ignoreCase = true) && channelManagingEditor.isEmpty() -> {
              startCapture(TextField.CHANNEL_MANAGING_EDITOR)
            }
            local.equals("creator", ignoreCase = true) && nsMatches(ns, DC_NS) && channelDcCreator.isEmpty() -> {
              startCapture(TextField.CHANNEL_DC_CREATOR)
            }
          }
          return
        }
        if (depth == channelChildDepth + 1) {
          if (inChannelImage && local.equals("url", ignoreCase = true) && channelImageUrl.isEmpty()) {
            startCapture(TextField.CHANNEL_IMAGE_URL)
          } else if (inChannelOwner && local.equals("name", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && channelOwnerName.isEmpty()) {
            startCapture(TextField.CHANNEL_OWNER_NAME)
          }
        }
        return
      }

      if (depth == itemDepth + 1) {
        when {
          (local.equals("enclosure", ignoreCase = true) && !ns.equals(ATOM_NS, ignoreCase = false)) ||
            (local.equals("content", ignoreCase = true) && nsMatches(ns, MEDIA_NS)) -> {
            if (draft.primaryEnclosureUrl == null) {
              val url = attrIgnoreCase(attributes, "url")?.trim()
              val type = attrIgnoreCase(attributes, "type").orEmpty().trim()
              if (isAudioCandidate(url, type) && url != null) {
                draft.primaryEnclosureUrl = url
                draft.primaryEnclosureType = type
                draft.primaryEnclosureLength = (attrIgnoreCase(attributes, "length") ?: attrIgnoreCase(attributes, "fileSize"))
                  ?.toLongOrNull()
                  ?.coerceAtLeast(0L)
                  ?: 0L
              }
            }
          }
          local.equals("link", ignoreCase = true) && ns.equals(ATOM_NS, ignoreCase = false) -> {
            if (draft.atomEnclosureUrl == null && attrIgnoreCase(attributes, "rel").equals("enclosure", ignoreCase = true)) {
              val url = attrIgnoreCase(attributes, "href")?.trim()
              val type = attrIgnoreCase(attributes, "type").orEmpty().trim()
              if (isAudioCandidate(url, type) && url != null) {
                draft.atomEnclosureUrl = url
                draft.atomEnclosureType = type
                draft.atomEnclosureLength = attrIgnoreCase(attributes, "length")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
              }
            }
          }
          local.equals("image", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesImageHref.isEmpty() -> {
            draft.itunesImageHref = attrIgnoreCase(attributes, "href").orEmpty().trim()
          }
          local.equals("thumbnail", ignoreCase = true) && nsMatches(ns, MEDIA_NS) && draft.mediaThumbnailUrl.isEmpty() -> {
            draft.mediaThumbnailUrl = attrIgnoreCase(attributes, "url").orEmpty().trim()
          }
          local.equals("guid", ignoreCase = true) && draft.guid.isEmpty() -> startCapture(TextField.ITEM_GUID)
          local.equals("title", ignoreCase = true) && ns == ITUNES_NS && draft.itunesTitle.isEmpty() -> {
            startCapture(TextField.ITEM_ITUNES_TITLE)
          }
          local.equals("title", ignoreCase = true) && ns.isEmpty() && draft.title.isEmpty() -> startCapture(TextField.ITEM_TITLE)
          local.equals("title", ignoreCase = true) && draft.title.isEmpty() -> startCapture(TextField.ITEM_TITLE)
          local.equals("encoded", ignoreCase = true) && nsMatches(ns, CONTENT_NS) && draft.contentEncoded.isEmpty() -> {
            startCapture(TextField.ITEM_CONTENT_ENCODED)
          }
          local.equals("description", ignoreCase = true) && draft.description.isEmpty() -> startCapture(TextField.ITEM_DESC)
          local.equals("summary", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesSummary.isEmpty() -> {
            startCapture(TextField.ITEM_ITUNES_SUMMARY)
          }
          local.equals("subtitle", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesSubtitle.isEmpty() -> {
            startCapture(TextField.ITEM_ITUNES_SUBTITLE)
          }
          local.equals("pubDate", ignoreCase = true) && draft.pubDate.isEmpty() -> startCapture(TextField.ITEM_PUB_DATE)
          local.equals("date", ignoreCase = true) && nsMatches(ns, DC_NS) && draft.dcDate.isEmpty() -> {
            startCapture(TextField.ITEM_DC_DATE)
          }
          local.equals("duration", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesDuration.isEmpty() -> {
            startCapture(TextField.ITEM_ITUNES_DURATION)
          }
          local.equals("link", ignoreCase = true) && draft.link.isEmpty() -> startCapture(TextField.ITEM_LINK)
          local.equals("transcript", ignoreCase = true) && nsMatches(ns, PODCAST_NS) && ns.isNotEmpty() -> {
            draft.considerTranscript(
              url = attrIgnoreCase(attributes, "url")?.trim().orEmpty(),
              type = attrIgnoreCase(attributes, "type").orEmpty().trim(),
            )
          }
          local.equals("author", ignoreCase = true) && ns == ITUNES_NS && draft.itunesAuthor.isEmpty() -> {
            startCapture(TextField.ITEM_ITUNES_AUTHOR)
          }
          local.equals("creator", ignoreCase = true) && nsMatches(ns, DC_NS) && draft.dcCreator.isEmpty() -> {
            startCapture(TextField.ITEM_DC_CREATOR)
          }
          local.equals("author", ignoreCase = true) && draft.author.isEmpty() -> startCapture(TextField.ITEM_AUTHOR)
        }
      }
    }

    private fun startAtomElement(
      local: String,
      ns: String,
      attributes: Attributes,
    ) {
      if (captureDepth >= 0) return

      if (!inItem) {
        if (depth == 2) {
          when {
            local.equals("entry", ignoreCase = true) -> {
              inItem = true
              itemDepth = depth
              draft.clear()
            }
            local.equals("author", ignoreCase = true) && ns == ITUNES_NS && atomItunesAuthor.isEmpty() -> {
              startCapture(TextField.ATOM_ITUNES_AUTHOR)
            }
            local.equals("author", ignoreCase = true) -> inAtomAuthor = true
            local.equals("title", ignoreCase = true) && atomTitle.isEmpty() -> startCapture(TextField.ATOM_TITLE)
            local.equals("subtitle", ignoreCase = true) && atomSubtitle.isEmpty() -> startCapture(TextField.ATOM_SUBTITLE)
            local.equals("summary", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && atomItunesSummary.isEmpty() -> {
              startCapture(TextField.ATOM_ITUNES_SUMMARY)
            }
            local.equals("image", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && atomItunesImage.isEmpty() -> {
              atomItunesImage = attrIgnoreCase(attributes, "href").orEmpty().trim()
            }
            local.equals("logo", ignoreCase = true) && atomLogo.isEmpty() -> startCapture(TextField.ATOM_LOGO)
            local.equals("icon", ignoreCase = true) && atomIcon.isEmpty() -> startCapture(TextField.ATOM_ICON)
            local.equals("link", ignoreCase = true) && atomLink.isEmpty() -> {
              val rel = attrIgnoreCase(attributes, "rel")
              if (rel.isNullOrBlank() || rel.equals("alternate", ignoreCase = true)) {
                atomLink = attrIgnoreCase(attributes, "href").orEmpty().trim()
              }
            }
          }
        } else if (depth == 3 && inAtomAuthor && local.equals("name", ignoreCase = true) && atomAuthorName.isEmpty()) {
          startCapture(TextField.ATOM_AUTHOR_NAME)
        }
        return
      }

      if (depth == itemDepth + 1) {
        when {
          local.equals("link", ignoreCase = true) -> {
            val rel = attrIgnoreCase(attributes, "rel")
            if (rel.equals("enclosure", ignoreCase = true)) {
              if (draft.primaryEnclosureUrl == null) {
                val href = attrIgnoreCase(attributes, "href")?.trim()
                val type = attrIgnoreCase(attributes, "type").orEmpty().trim()
                if (isAudioCandidate(href, type) && href != null) {
                  draft.primaryEnclosureUrl = href
                  draft.primaryEnclosureType = type
                  draft.primaryEnclosureLength = attrIgnoreCase(attributes, "length")?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                }
              }
            } else if ((rel.isNullOrBlank() || rel.equals("alternate", ignoreCase = true)) && draft.alternateLink.isEmpty()) {
              draft.alternateLink = attrIgnoreCase(attributes, "href").orEmpty().trim()
            }
          }
          local.equals("author", ignoreCase = true) -> inEntryAuthor = true
          local.equals("id", ignoreCase = true) && draft.guid.isEmpty() -> startCapture(TextField.ENTRY_ID)
          local.equals("title", ignoreCase = true) && draft.title.isEmpty() -> startCapture(TextField.ENTRY_TITLE)
          local.equals("content", ignoreCase = true) && draft.contentEncoded.isEmpty() -> startCapture(TextField.ENTRY_CONTENT)
          local.equals("summary", ignoreCase = true) && ns == ITUNES_NS && draft.itunesSummary.isEmpty() -> {
            startCapture(TextField.ENTRY_ITUNES_SUMMARY)
          }
          local.equals("summary", ignoreCase = true) && draft.description.isEmpty() -> startCapture(TextField.ENTRY_SUMMARY)
          local.equals("published", ignoreCase = true) && draft.atomPublished.isEmpty() -> startCapture(TextField.ENTRY_PUBLISHED)
          local.equals("updated", ignoreCase = true) && draft.atomUpdated.isEmpty() -> startCapture(TextField.ENTRY_UPDATED)
          local.equals("duration", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesDuration.isEmpty() -> {
            startCapture(TextField.ENTRY_ITUNES_DURATION)
          }
          local.equals("image", ignoreCase = true) && nsMatches(ns, ITUNES_NS) && draft.itunesImageHref.isEmpty() -> {
            draft.itunesImageHref = attrIgnoreCase(attributes, "href").orEmpty().trim()
          }
        }
      } else if (depth == itemDepth + 2 && inEntryAuthor && local.equals("name", ignoreCase = true) && draft.author.isEmpty()) {
        startCapture(TextField.ENTRY_AUTHOR_NAME)
      }
    }

    private fun startCapture(field: TextField) {
      captureDepth = depth
      captureField = field
      textBuf.setLength(0)
    }

    override fun characters(
      ch: CharArray,
      start: Int,
      length: Int,
    ) {
      if (captureDepth >= 0 && length > 0) {
        textBuf.append(ch, start, length)
      }
    }

    override fun endElement(
      uri: String?,
      localName: String?,
      qName: String?,
    ) {
      if (captureDepth == depth) {
        val value = textBuf.toString().trim()
        textBuf.setLength(0)
        when (captureField) {
          TextField.CHANNEL_TITLE -> channelTitle = value
          TextField.CHANNEL_LINK -> channelLink = value
          TextField.CHANNEL_LANGUAGE -> channelLanguage = value
          TextField.CHANNEL_DESC -> channelDesc = value
          TextField.CHANNEL_ITUNES_SUMMARY -> channelItunesSummary = value
          TextField.CHANNEL_ITUNES_SUBTITLE -> channelItunesSubtitle = value
          TextField.CHANNEL_ITUNES_AUTHOR -> channelItunesAuthor = value
          TextField.CHANNEL_MANAGING_EDITOR -> channelManagingEditor = value
          TextField.CHANNEL_DC_CREATOR -> channelDcCreator = value
          TextField.CHANNEL_IMAGE_URL -> channelImageUrl = value
          TextField.CHANNEL_OWNER_NAME -> channelOwnerName = value
          TextField.ATOM_TITLE -> atomTitle = value
          TextField.ATOM_SUBTITLE -> atomSubtitle = value
          TextField.ATOM_ITUNES_SUMMARY -> atomItunesSummary = value
          TextField.ATOM_AUTHOR_NAME -> atomAuthorName = value
          TextField.ATOM_ITUNES_AUTHOR -> atomItunesAuthor = value
          TextField.ATOM_LOGO -> atomLogo = value
          TextField.ATOM_ICON -> atomIcon = value
          TextField.ITEM_GUID -> draft.guid = value
          TextField.ITEM_ITUNES_TITLE -> draft.itunesTitle = value
          TextField.ITEM_TITLE -> draft.title = value
          TextField.ITEM_CONTENT_ENCODED -> draft.contentEncoded = value
          TextField.ITEM_DESC -> draft.description = value
          TextField.ITEM_ITUNES_SUMMARY -> draft.itunesSummary = value
          TextField.ITEM_ITUNES_SUBTITLE -> draft.itunesSubtitle = value
          TextField.ITEM_PUB_DATE -> draft.pubDate = value
          TextField.ITEM_DC_DATE -> draft.dcDate = value
          TextField.ITEM_ITUNES_DURATION -> draft.itunesDuration = value
          TextField.ITEM_LINK -> draft.link = value
          TextField.ITEM_ITUNES_AUTHOR -> draft.itunesAuthor = value
          TextField.ITEM_DC_CREATOR -> draft.dcCreator = value
          TextField.ITEM_AUTHOR -> draft.author = value
          TextField.ENTRY_ID -> draft.guid = value
          TextField.ENTRY_TITLE -> draft.title = value
          TextField.ENTRY_CONTENT -> draft.contentEncoded = value
          TextField.ENTRY_SUMMARY -> draft.description = value
          TextField.ENTRY_ITUNES_SUMMARY -> draft.itunesSummary = value
          TextField.ENTRY_PUBLISHED -> draft.atomPublished = value
          TextField.ENTRY_UPDATED -> draft.atomUpdated = value
          TextField.ENTRY_ITUNES_DURATION -> draft.itunesDuration = value
          TextField.ENTRY_AUTHOR_NAME -> draft.author = value
          null -> Unit
        }
        captureDepth = -1
        captureField = null
      }

      when (mode) {
        FeedMode.RSS -> {
          if (inItem && depth == itemDepth) {
            finalizeRssItem()
            inItem = false
            itemDepth = -1
          } else if (!inItem) {
            if (depth == channelChildDepth) {
              inChannelImage = false
              inChannelOwner = false
            } else if (depth == channelDepth) {
              channelDepth = -1
            }
          }
        }
        FeedMode.ATOM -> {
          if (inItem && depth == itemDepth) {
            finalizeAtomEntry()
            inItem = false
            itemDepth = -1
          } else if (inItem && depth == itemDepth + 1) {
            inEntryAuthor = false
          } else if (!inItem && depth == 2) {
            inAtomAuthor = false
          }
        }
        null -> Unit
      }

      depth--
    }

    private fun finalizeRssItem() {
      val audioUrl = draft.primaryEnclosureUrl ?: draft.atomEnclosureUrl ?: return
      val mimeType = if (draft.primaryEnclosureUrl != null) draft.primaryEnclosureType else draft.atomEnclosureType
      val fileSize = if (draft.primaryEnclosureUrl != null) draft.primaryEnclosureLength else draft.atomEnclosureLength
      val episodeId = uniqueEpisodeId(draft.guid, audioUrl, seenEpisodeIds)
      val title = draft.itunesTitle
        .ifBlank { draft.title }
        .ifBlank { audioUrl.substringAfterLast('/').substringBefore('?').ifBlank { "Untitled Episode" } }
        .trim()
      val rawNotes = longestNonBlank(
        draft.contentEncoded,
        draft.description,
        draft.itunesSummary,
        draft.itunesSubtitle,
      )
      val description = PodcastTextFormatter.cleanShowNotes(rawNotes)
      val pubDateText = draft.pubDate.ifBlank { draft.dcDate }.trim()
      val pubDateMillis = PodcastTextFormatter.parsePubDateMillis(pubDateText)
      val durationSeconds = PodcastTextFormatter.parseDurationSeconds(draft.itunesDuration)
      val imageUrl = draft.itunesImageHref.ifBlank { draft.mediaThumbnailUrl }.trim()
      val author = draft.itunesAuthor
        .ifBlank { draft.dcCreator }
        .ifBlank { draft.author }
        .trim()

      episodes += PodcastEpisode(
        id = episodeId,
        guid = draft.guid,
        title = title,
        description = description,
        audioUrl = audioUrl,
        mimeType = mimeType,
        fileSizeBytes = fileSize,
        pubDateText = pubDateText,
        pubDateMillis = pubDateMillis,
        durationSeconds = durationSeconds,
        imageUrl = imageUrl,
        link = draft.link,
        author = author,
        order = episodes.size + 1,
        transcriptUrl = draft.transcriptUrl,
      )
    }

    private fun finalizeAtomEntry() {
      val audioUrl = draft.primaryEnclosureUrl ?: return
      val episodeId = uniqueEpisodeId(draft.guid, audioUrl, seenEpisodeIds)
      val epTitle = draft.title.ifBlank { "Untitled Episode" }.trim()
      val rawNotes = longestNonBlank(
        draft.contentEncoded,
        draft.description,
        draft.itunesSummary,
      )
      val pubDateText = draft.atomPublished.ifBlank { draft.atomUpdated }.trim()
      episodes += PodcastEpisode(
        id = episodeId,
        guid = draft.guid,
        title = epTitle,
        description = PodcastTextFormatter.cleanShowNotes(rawNotes),
        audioUrl = audioUrl,
        mimeType = draft.primaryEnclosureType,
        fileSizeBytes = draft.primaryEnclosureLength,
        pubDateText = pubDateText,
        pubDateMillis = PodcastTextFormatter.parsePubDateMillis(pubDateText),
        durationSeconds = PodcastTextFormatter.parseDurationSeconds(draft.itunesDuration),
        imageUrl = draft.itunesImageHref.trim(),
        link = draft.alternateLink,
        author = draft.author.trim(),
        order = episodes.size + 1,
      )
    }

    fun buildResult(): ParsedPodcastFeed {
      val parsedMode = mode ?: throw PodcastException("订阅源内容为空，无法解析")
      if (episodes.isEmpty()) {
        throw PodcastException("该订阅源中未找到可播放的音频单集")
      }
      return when (parsedMode) {
        FeedMode.RSS -> {
          val coverUrl = channelItunesImage.ifBlank { channelImageUrl }.trim()
          val author = channelItunesAuthor
            .ifBlank { channelManagingEditor }
            .ifBlank { channelOwnerName }
            .ifBlank { channelDcCreator }
            .trim()
          val description = PodcastTextFormatter.cleanShowNotes(
            channelDesc
              .ifBlank { channelItunesSummary }
              .ifBlank { channelItunesSubtitle },
          )
          val finalizedEpisodes = if (coverUrl.isNotEmpty()) {
            episodes.map { ep -> if (ep.imageUrl.isEmpty()) ep.copy(imageUrl = coverUrl) else ep }
          } else {
            episodes
          }
          val feed = PodcastFeed(
            feedId = PodcastIds.feedIdForUrl(feedUrl),
            feedUrl = feedUrl,
            title = channelTitle.ifBlank { feedUrl }.trim(),
            author = author,
            description = description,
            coverUrl = coverUrl,
            link = channelLink.trim(),
            language = channelLanguage.trim(),
            enabled = true,
            sortNewestFirst = true,
            addedAt = nowMillis,
            lastUpdatedAt = nowMillis,
            episodeCount = finalizedEpisodes.size,
          )
          ParsedPodcastFeed(feed = feed, episodes = finalizedEpisodes)
        }
        FeedMode.ATOM -> {
          val coverUrl = atomItunesImage
            .ifBlank { atomLogo }
            .ifBlank { atomIcon }
            .trim()
          val author = atomAuthorName.ifBlank { atomItunesAuthor }.trim()
          val finalizedEpisodes = episodes.map { ep ->
            var updated = ep
            if (updated.imageUrl.isEmpty() && coverUrl.isNotEmpty()) updated = updated.copy(imageUrl = coverUrl)
            if (updated.author.isEmpty() && author.isNotEmpty()) updated = updated.copy(author = author)
            updated
          }
          val feed = PodcastFeed(
            feedId = PodcastIds.feedIdForUrl(feedUrl),
            feedUrl = feedUrl,
            title = atomTitle.ifBlank { feedUrl }.trim(),
            author = author,
            description = PodcastTextFormatter.cleanShowNotes(atomSubtitle.ifBlank { atomItunesSummary }),
            coverUrl = coverUrl,
            link = atomLink.trim(),
            enabled = true,
            sortNewestFirst = true,
            addedAt = nowMillis,
            lastUpdatedAt = nowMillis,
            episodeCount = finalizedEpisodes.size,
          )
          ParsedPodcastFeed(feed = feed, episodes = finalizedEpisodes)
        }
      }
    }
  }

  private class OpmlSaxHandler :
    DefaultHandler(),
    ResettableHandler {
    private var depth = 0
    val outlines = mutableListOf<OpmlOutline>()
    private val seenUrls = HashSet<String>()

    override fun reset() {
      depth = 0
      outlines.clear()
      seenUrls.clear()
    }

    override fun startElement(
      uri: String?,
      localName: String?,
      qName: String?,
      attributes: Attributes,
    ) {
      depth++
      val local = resolveLocalName(localName, qName)
      if (depth == 1 && !local.equals("opml", ignoreCase = true)) {
        throw PodcastException("不是有效的 OPML 文件")
      }
      if (local.equals("outline", ignoreCase = true)) {
        val xmlUrl = attrIgnoreCase(attributes, "xmlUrl")
        if (!xmlUrl.isNullOrBlank() && PodcastIds.isSupportedHttpUrl(xmlUrl)) {
          val normalized = PodcastIds.normalizeFeedUrl(xmlUrl)
          if (seenUrls.add(normalized)) {
            val title = attrIgnoreCase(attributes, "title")
              ?.takeIf { it.isNotBlank() }
              ?: attrIgnoreCase(attributes, "text")?.takeIf { it.isNotBlank() }
              ?: normalized
            val htmlUrl = attrIgnoreCase(attributes, "htmlUrl").orEmpty()
            outlines += OpmlOutline(title = title.trim(), feedUrl = normalized, htmlUrl = htmlUrl.trim())
          }
        }
      }
    }

    override fun endElement(
      uri: String?,
      localName: String?,
      qName: String?,
    ) {
      depth--
    }
  }

  private fun resolveLocalName(
    localName: String?,
    qName: String?,
  ): String {
    if (!localName.isNullOrEmpty()) return localName
    return qName.orEmpty().substringAfter(':')
  }

  private fun nsMatches(
    actual: String,
    expected: String,
  ): Boolean = actual.isEmpty() || actual == expected

  private fun attrIgnoreCase(
    attributes: Attributes,
    name: String,
  ): String? {
    attributes.getValue(name)?.let { return it }
    for (i in 0 until attributes.length) {
      val local = attributes.getLocalName(i).ifEmpty { attributes.getQName(i).substringAfter(':') }
      if (local.equals(name, ignoreCase = true)) {
        return attributes.getValue(i)
      }
    }
    return null
  }

  private fun longestNonBlank(
    a: String,
    b: String,
    c: String,
    d: String = "",
  ): String {
    var best = ""
    var bestLen = 0
    val candidates = arrayOf(a, b, c, d)
    for (candidate in candidates) {
      val len = candidate.length
      if (len > bestLen) {
        best = candidate
        bestLen = len
      }
    }
    return best
  }

  private fun transcriptPreference(
    url: String,
    type: String,
  ): Int = when {
    type.contains("vtt", ignoreCase = true) || url.substringBefore('?').endsWith(".vtt", ignoreCase = true) -> 2
    type.substringBefore(';').trim().equals("application/x-subrip", ignoreCase = true) -> 1
    type.contains("srt", ignoreCase = true) || url.substringBefore('?').endsWith(".srt", ignoreCase = true) -> 1
    else -> 0
  }

  private fun isAudioCandidate(
    url: String?,
    mimeType: String?,
  ): Boolean {
    if (url.isNullOrBlank() || !PodcastIds.isSupportedHttpUrl(url)) return false
    val mime = mimeType?.lowercase().orEmpty()
    val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
    return when {
      mime.startsWith("audio/") -> true
      mime == "application/ogg" ||
        mime == "application/x-mpegurl" ||
        mime == "application/vnd.apple.mpegurl" -> true
      mime.startsWith("image/") || mime.startsWith("text/") || mime == "application/pdf" -> false
      mime.startsWith("video/") -> ext in setOf("mp3", "m4a", "aac", "ogg", "opus", "m3u8")
      mime.isBlank() || mime == "application/octet-stream" || mime == "binary/octet-stream" -> {
        ext.isBlank() || ext in audioExtensions
      }
      else -> ext in audioExtensions
    }
  }

  private fun uniqueEpisodeId(
    guid: String,
    audioUrl: String,
    seen: MutableSet<String>,
  ): String {
    val base = PodcastIds.episodeIdFor(guid, audioUrl)
    if (seen.add(base)) return base
    var suffix = 2
    while (true) {
      val candidate = "${base}_$suffix"
      if (seen.add(candidate)) return candidate
      suffix++
    }
  }
}
