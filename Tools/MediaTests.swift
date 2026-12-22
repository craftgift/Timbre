import Foundation

@main
struct MediaTests {
  static func main() throws {
    let legacy = try JSONDecoder().decode(Book.self, from: Data(#"{"id":"b","title":"旧书","kind":"jdr","position":{"chapterIndex":0,"seconds":12},"chapters":[{"id":"a","title":"A"}]}"#.utf8))
    precondition(legacy.position.seconds == 12 && legacy.chapters.count == 1)
    let classic = try ChapterPage.parse(#"[{"id":"1","title":"一"}]"#, size: nil, first: true)
    precondition(classic.items.count == 1)
    let list = try ChapterPage.parse(#"{"items":[{"id":"b","artist":"唱","duration":4},{"trackId":"a","anchor":"读"},{"id":"a"}],"nextCursor":"  abc  ","isStream":true}"#, size: 3, first: true)
    precondition(list.cursor == "  abc  " && list.items.count == 2 && list.stream)
    precondition(list.items[1].artistName == "读" && !list.items[0].liveHint)
    for bad in [#"{"items":[]}"#, #"{"items":[{"id":"1"},{"id":"2"}]}"#, #"{"items":[{"id":"1"}],"nextCursor":123}"#] {
      let parsed = try? ChapterPage.parse(bad, size: 1, first: true)
      precondition(parsed == nil)
    }
    let empty = try ChapterPage.parse(#"{"items":[],"nextCursor":null}"#, size: 2, first: false)
    precondition(empty.cursor == nil)
    precondition(PagingOptions(pageSize: 100, prefetchDistance: 80).distance == 19)
    let captions = try Caption.parse(#"[{"start":12100,"text":"第二句"},{"start":200,"text":"第一句"}]"#)
    precondition(captions.first?.end == 12.1 && captions.last?.end == 16.1 && captions[0].lrc == "[00:00.20]第一句")
    var book = legacy
    book.bookmarks = [Bookmark(chapterIndex: 0, seconds: 3, title: "mark")]
    book.remapChapters(list.items, reset: false)
    precondition(book.position.chapterIndex == 1 && book.position.seconds == 12 && book.bookmarks.first?.chapterIndex == 1)
    book.remapChapters(list.items, reset: true)
    precondition(book.position.seconds == 0 && book.position.chapterIndex == 0)
    var shuffle = ChapterShuffle()
    var i = 0
    var seen: Set<Int> = [0]
    while let n = shuffle.next(after: i, count: 12) {
      precondition(seen.insert(n).inserted)
      i = n
    }
    precondition(seen.count == 12 && shuffle.previous(from: i) != nil)
    precondition(ListeningMode.repeatAll.forward(8, count: 9) == 0)
    precondition(ListeningMode.sequential.forward(8, count: 9) == nil)
    let rss = #"<rss xmlns:itunes="urn:test"><channel><title>节目</title><item><title><![CDATA[第一集]]></title><enclosure url="https://example.org/1.mp3"/><itunes:duration>01:04:03</itunes:duration></item></channel></rss>"#
    let atom = #"<feed><entry><title>Track</title><link rel="enclosure" href="/talk.m4a"/></entry></feed>"#
    let opml = #"<opml><body><outline text="小说"><outline text="节目" xmlUrl="https://example.org/feed"/><outline xmlUrl="https://example.org/feed"/></outline></body></opml>"#
    let r = try PodcastXML.read(Data(rss.utf8), base: nil)
    let a = try PodcastXML.read(Data(atom.utf8), base: URL(string: "https://example.org/"))
    let o = try PodcastXML.read(Data(opml.utf8), base: nil)
    precondition(r.title == "节目" && r.episodes[0].duration == 3843 && r.episodes[0].title == "第一集")
    precondition(a.episodes[0].remoteURL == "https://example.org/talk.m4a")
    precondition(o.subscriptions.count == 1 && o.subscriptions[0].folder == "小说")
    let archived = try JSONDecoder().decode(BackupJSONValue.self, from: Data(#"[{"feed":{"feedId":"keep","feedUrl":"https://example.org/feed","title":"old","language":"zh"},"episodes":[{"id":"e1"}]}]"#.utf8))
    let merged = MediaBackup.saving(o.subscriptions, over: archived)!
    let row = merged.objectValue!["entries"]!.arrayValue![0].objectValue!
    precondition(row["episodes"]?.arrayValue?.count == 1 && row["feed"]?.objectValue?["feedId"] == .string("keep"))
    precondition(MediaBackup.restoring(merged, into: []).first?.folder == "小说")
    precondition(MediaBackup.restoring(archived, into: o.subscriptions).count == 1)
    precondition(MediaBackup.feedKey("https://EXAMPLE.org:443/feed#u") == MediaBackup.feedKey("https://example.org/feed"))
    precondition(MediaBackup.feedKey("file:///private") == nil)
    let suite = "Timbre.tests." + UUID().uuidString
    let prefs = UserDefaults(suiteName: suite)!
    defer { prefs.removePersistentDomain(forName: suite) }
    prefs.set(["b":"故事"], forKey: "shelf.groups")
    prefs.set("shuffle", forKey: "play-mode.b")
    prefs.set(try JSONEncoder().encode(o.subscriptions), forKey: "podcasts.v1")
    var extras: [String: BackupJSONValue] = ["future": .int(99)]
    MediaBackup.update(&extras, books: [legacy], defaults: prefs)
    precondition(extras["podcasts"] == nil && extras["future"] == .int(99))
    prefs.set(true, forKey: "backup.podcastLinks")
    MediaBackup.update(&extras, books: [legacy], defaults: prefs)
    precondition(extras["podcasts"] != nil)
    for k in ["shelf.groups","play-mode.b","podcasts.v1"] { prefs.removeObject(forKey: k) }
    MediaBackup.restore(extras, books: [legacy], defaults: prefs)
    precondition(prefs.string(forKey: "play-mode.b") == "shuffle")
    precondition(prefs.dictionary(forKey: "shelf.groups")?["b"] as? String == "故事")
    let recovered = try JSONDecoder().decode([PodcastFeed].self, from: prefs.data(forKey: "podcasts.v1")!)
    precondition(recovered == o.subscriptions)
    print("Timbre iOS media, paging, migration, podcast and backup checks passed")
  }
}
