import Foundation
import CryptoKit

extension Notification.Name {
  static let mediaBackupRestored = Notification.Name("timbre.media.restored")
}

enum MediaBackup {
  private static func digest(_ value: String) -> String {
    SHA256.hash(data: Data(value.utf8)).map { String(format: "%02x", $0) }.joined()
  }

  // Match the Android RSS feed ID. The URL itself belongs only in the opt-in subscriptions section.
  static func feedKey(_ raw: String) -> String? {
    guard let url = PodcastFeed.web(raw), var c = URLComponents(url: url, resolvingAgainstBaseURL: false) else { return nil }
    c.fragment = nil
    c.host = c.host?.lowercased()
    c.scheme = c.scheme?.lowercased()
    if (c.scheme == "https" && c.port == 443) || (c.scheme == "http" && c.port == 80) { c.port = nil }
    if c.path.isEmpty { c.path = "/" }
    guard let normalized = c.string else { return nil }
    return String(digest(normalized).prefix(24))
  }

  private static func key(_ item: BackupJSONValue) -> String? {
    guard case let .string(url)? = item.objectValue?["feed"]?.objectValue?["feedUrl"] else { return nil }
    return feedKey(url)
  }

  // Android originally wrote an array and now uses an object. Retain unknown fields,
  // episode payloads and feeds only present on the other device.
  static func saving(_ feeds: [PodcastFeed], over previous: BackupJSONValue?) -> BackupJSONValue? {
    var fields = previous?.objectValue ?? [:]
    if previous != nil && previous?.arrayValue == nil && previous?.objectValue == nil { return previous }
    if fields["entries"] != nil && fields["entries"]?.arrayValue == nil { return previous }
    var entries = fields["entries"]?.arrayValue ?? previous?.arrayValue ?? []
    var names = fields["folders"]?.arrayValue ?? []
    var indexes = [String: Int]()
    for (index, row) in entries.enumerated() {
      if let id = key(row) { indexes[id] = index }
    }
    var changed = false
    for feed in feeds {
      guard let id = feedKey(feed.id) else { continue }
      let index = indexes[id] ?? entries.count
      var row: [String: BackupJSONValue] = index < entries.count ? entries[index].objectValue ?? [:] : [:]
      var info = row["feed"]?.objectValue ?? [:]
      info["feedId"] = info["feedId"] ?? .string(id)
      info["feedUrl"] = .string(feed.id)
      info["title"] = .string(feed.title)
      info["enabled"] = .bool(feed.enabled)
      info["sortNewestFirst"] = .bool(!feed.reversed)
      row["feed"] = .object(info)
      row["folderName"] = feed.folder.isEmpty ? .null : .string(feed.folder)
      if !feed.folder.isEmpty && !names.contains(.string(feed.folder)) { names.append(.string(feed.folder)) }
      if index < entries.count { entries[index] = .object(row) }
      else { indexes[id] = index; entries.append(.object(row)) }
      changed = true
    }
    guard changed else { return previous }
    fields["entries"] = .array(entries)
    fields["folders"] = .array(names)
    return .object(fields)
  }

  static func restoring(_ value: BackupJSONValue, into existing: [PodcastFeed]) -> [PodcastFeed] {
    var result = existing
    var ids = Set(existing.compactMap { feedKey($0.id) })
    for row in value.objectValue?["entries"]?.arrayValue ?? value.arrayValue ?? [] {
      guard let id = key(row), let info = row.objectValue?["feed"]?.objectValue,
            case let .string(url)? = info["feedUrl"], case let .string(title)? = info["title"],
            ids.insert(id).inserted else { continue }
      var feed = PodcastFeed(id: url, title: title)
      if case let .string(folder)? = row.objectValue?["folderName"] { feed.folder = folder }
      if case let .bool(enabled)? = info["enabled"] { feed.enabled = enabled }
      if case let .bool(newest)? = info["sortNewestFirst"] { feed.reversed = !newest }
      result.append(feed)
    }
    return result
  }

  static func bookKey(_ book: Book) -> String {
    let id: String
    switch book.kind {
    case .jdr, .cloud, .podcast:
      id = (book.sourceId ?? "") + "\n" + (book.remoteBookId ?? book.id)
    default: id = BackupRemoteIds.bookKey(book)
    }
    return digest(book.kind.rawValue + "\n" + id)
  }

  static func update(_ extras: inout [String: BackupJSONValue], books: [Book], defaults: UserDefaults = .standard) {
    let folders = defaults.dictionary(forKey: "shelf.groups") as? [String:String] ?? [:]
    var map = extras["iosMediaV1"]?.objectValue ?? [:]
    for book in books {
      let id = bookKey(book)
      var info = map[id]?.objectValue ?? [:]
      if let folder = folders[book.id] { info["folder"] = .string(folder) }
      if let mode = defaults.string(forKey: "play-mode." + book.id) { info["mode"] = .string(mode) }
      if !info.isEmpty { map[id] = .object(info) }
    }
    if !map.isEmpty { extras["iosMediaV1"] = .object(map) }
    if defaults.bool(forKey: "backup.podcastLinks"),
       let data = defaults.data(forKey: "podcasts.v1"), let feeds = try? JSONDecoder().decode([PodcastFeed].self, from: data) {
      extras["podcasts"] = saving(feeds, over: extras["podcasts"])
    }
  }

  static func restore(_ extras: [String: BackupJSONValue], books: [Book], defaults: UserDefaults = .standard) {
    if let map = extras["iosMediaV1"]?.objectValue {
      var names = defaults.stringArray(forKey: "shelf.names") ?? []
      var folders = defaults.dictionary(forKey: "shelf.groups") as? [String:String] ?? [:]
      for book in books {
        guard let info = map[bookKey(book)]?.objectValue else { continue }
        if case let .string(folder)? = info["folder"], !folder.isEmpty, folders[book.id] == nil {
          if !names.contains(folder) { names.append(folder) }
          folders[book.id] = folder
        }
        let key = "play-mode." + book.id
        if case let .string(mode)? = info["mode"], ListeningMode(rawValue: mode) != nil, defaults.string(forKey: key) == nil {
          defaults.set(mode, forKey: key)
        }
      }
      defaults.set(names, forKey: "shelf.names")
      defaults.set(folders, forKey: "shelf.groups")
    }
    if defaults.bool(forKey: "backup.podcastLinks"), let podcasts = extras["podcasts"] {
      let old = defaults.data(forKey: "podcasts.v1") ?? Data("[]".utf8)
      if let existing = try? JSONDecoder().decode([PodcastFeed].self, from: old),
         let data = try? JSONEncoder().encode(restoring(podcasts, into: existing)) {
        defaults.set(data, forKey: "podcasts.v1")
      }
    }
    NotificationCenter.default.post(name: .mediaBackupRestored, object: nil)
  }
}
