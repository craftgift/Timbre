package voice.core.podcast

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RssFeedParserTest {

  @Test
  fun `parses podcast namespace transcript url preferring vtt over srt`() {
    val xml = """
      <?xml version="1.0" encoding="UTF-8"?>
      <rss version="2.0" xmlns:podcast="http://podcastindex.org/namespace/1.0">
        <channel>
          <title>Transcript Feed</title>
          <item>
            <title>带字幕单集</title>
            <guid>ep-t</guid>
            <enclosure url="https://cdn.example.com/t.mp3" type="audio/mpeg" />
            <podcast:transcript url="https://cdn.example.com/t.srt" type="application/srt" />
            <podcast:transcript url="https://cdn.example.com/t.vtt" type="text/vtt" />
          </item>
          <item>
            <title>无字幕单集</title>
            <guid>ep-plain</guid>
            <enclosure url="https://cdn.example.com/p.mp3" type="audio/mpeg" />
          </item>
        </channel>
      </rss>
    """.trimIndent()

    val parsed = RssFeedParser.parseFeed("https://example.com/feed.xml", xml, nowMillis = 1_000L)

    assertEquals("https://cdn.example.com/t.vtt", parsed.episodes[0].transcriptUrl)
    assertEquals("", parsed.episodes[1].transcriptUrl)
  }

  @Test
  fun `recognizes SubRip mime type without a file extension`() {
    val xml = """
      <rss version="2.0" xmlns:podcast="http://podcastindex.org/namespace/1.0">
        <channel>
          <title>Transcript Feed</title>
          <item>
            <title>SubRip</title>
            <guid>ep-srt</guid>
            <enclosure url="https://cdn.example.com/s.mp3" type="audio/mpeg" />
            <podcast:transcript url="https://cdn.example.com/transcript/123" type="application/x-subrip; charset=utf-8" />
          </item>
        </channel>
      </rss>
    """.trimIndent()

    val episode = RssFeedParser.parseFeed("https://example.com/feed.xml", xml, nowMillis = 1_000L).episodes.single()

    assertEquals("https://cdn.example.com/transcript/123", episode.transcriptUrl)
  }

  @Test
  fun `parses rss 2_0 podcast feed with itunes tags and html show notes`() {
    val xml = """
      <?xml version="1.0" encoding="UTF-8"?>
      <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd" xmlns:content="http://purl.org/rss/1.0/modules/content/">
        <channel>
          <title>机核游戏频道</title>
          <link>https://www.gcores.com</link>
          <description><![CDATA[<p>游戏播客介绍 &amp; 闲聊</p>]]></description>
          <language>zh-cn</language>
          <itunes:author>机核网</itunes:author>
          <itunes:image href="https://example.com/cover.png" />
          <item>
            <title>第2期：测试节目</title>
            <guid isPermaLink="false">ep-2</guid>
            <pubDate>Tue, 08 Dec 2026 23:53:46 +0800</pubDate>
            <itunes:duration>01:02:03</itunes:duration>
            <description><![CDATA[<p>第一段</p><p>第二段 &amp; 更多</p>]]></description>
            <enclosure url="http://cdn.example.com/ep2.mp3" type="audio/mpeg" length="123456" />
          </item>
          <item>
            <title>第1期：首期节目</title>
            <guid isPermaLink="false">ep-1</guid>
            <pubDate>Mon, 07 Dec 2026 12:00:00 +0800</pubDate>
            <itunes:duration>134</itunes:duration>
            <content:encoded><![CDATA[<ul><li>要点一</li><li>要点二</li></ul>]]></content:encoded>
            <enclosure url="https://cdn.example.com/ep1.m4a" type="audio/mp4" />
          </item>
          <item>
            <title>无音频文章</title>
            <guid>article-1</guid>
            <description>没有 enclosure</description>
          </item>
        </channel>
      </rss>
    """.trimIndent()

    val parsed = RssFeedParser.parseFeed("https://example.com/feed.xml", xml, nowMillis = 1_000L)

    assertEquals("机核游戏频道", parsed.feed.title)
    assertEquals("机核网", parsed.feed.author)
    assertEquals("游戏播客介绍 & 闲聊", parsed.feed.description)
    assertEquals("https://example.com/cover.png", parsed.feed.coverUrl)
    assertEquals(2, parsed.episodes.size)

    val ep2 = parsed.episodes[0]
    assertEquals("第2期：测试节目", ep2.title)
    assertEquals(3723, ep2.durationSeconds)
    assertEquals("http://cdn.example.com/ep2.mp3", ep2.audioUrl)
    assertEquals(123456L, ep2.fileSizeBytes)
    assertTrue(ep2.description.contains("第一段\n第二段 & 更多"))
    assertTrue(ep2.pubDateMillis > 0L)

    val ep1 = parsed.episodes[1]
    assertEquals("第1期：首期节目", ep1.title)
    assertEquals(134, ep1.durationSeconds)
    assertTrue(ep1.description.contains("• 要点一"))
  }

  @Test
  fun `parses atom feed with enclosure link`() {
    val atom = """
      <?xml version="1.0" encoding="utf-8"?>
      <feed xmlns="http://www.w3.org/2005/Atom" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
        <title>Atom Podcast</title>
        <subtitle>Atom show subtitle</subtitle>
        <author><name>Host Name</name></author>
        <logo>https://example.com/logo.jpg</logo>
        <entry>
          <title>Atom Episode 1</title>
          <id>atom-ep-1</id>
          <published>2026-12-01T10:00:00Z</published>
          <summary>Short summary</summary>
          <itunes:duration>15:30</itunes:duration>
          <link rel="enclosure" href="https://cdn.example.com/atom1.mp3" type="audio/mpeg" length="5000" />
        </entry>
      </feed>
    """.trimIndent()

    val parsed = RssFeedParser.parseFeed("https://example.com/atom.xml", atom)
    assertEquals("Atom Podcast", parsed.feed.title)
    assertEquals("Host Name", parsed.feed.author)
    assertEquals(1, parsed.episodes.size)
    assertEquals(930, parsed.episodes.single().durationSeconds)
    assertEquals("https://cdn.example.com/atom1.mp3", parsed.episodes.single().audioUrl)
  }

  @Test
  fun `parses nested opml outlines`() {
    val opml = """
      <?xml version="1.0" encoding="UTF-8"?>
      <opml version="2.0">
        <body>
          <outline text="Tech">
            <outline type="rss" text="Podcast A" xmlUrl="https://a.example.com/feed.xml" />
            <outline type="rss" title="Podcast B" xmlUrl="https://b.example.com/rss" />
          </outline>
        </body>
      </opml>
    """.trimIndent()

    val outlines = RssFeedParser.parseOpml(opml)
    assertEquals(2, outlines.size)
    assertEquals("Podcast A", outlines[0].title)
    assertEquals("https://a.example.com/feed.xml", outlines[0].feedUrl)
    assertEquals("Podcast B", outlines[1].title)
  }

  @Test
  fun `rejects rss feed without playable audio episodes`() {
    val xml = """
      <rss version="2.0"><channel><title>Text Blog</title><item><title>Post</title></item></channel></rss>
    """.trimIndent()

    assertFailsWith<PodcastException> {
      RssFeedParser.parseFeed("https://example.com/blog.xml", xml)
    }
  }
}
