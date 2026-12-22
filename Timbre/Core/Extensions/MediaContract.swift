import Foundation

struct PagingOptions: Codable, Hashable {
  var pageSize: Int?
  var prefetchDistance: Int?
  var size: Int { min(100, max(1, pageSize ?? 30)) }
  var distance: Int { min(100, 119 - size, max(0, prefetchDistance ?? 5)) }
}

struct ChapterPage {
  var items: [Chapter]
  var cursor: String?
  var stream = false

  static func parse(_ text: String, size: Int?, first: Bool) throws -> ChapterPage {
    guard let size else {
      return ChapterPage(items: try SourceContract.chapters(text), cursor: nil)
    }
    guard let page = try SourceContract.anyObject(text) as? [String: Any],
          let rows = page["items"] as? [Any], rows.count <= size,
          page["nextCursor"] == nil || page["nextCursor"] is NSNull || page["nextCursor"] is String,
          page["isStream"] == nil || page["isStream"] is Bool else {
      throw SourceContractError.shape("分页源返回的章节、游标或数量有误")
    }
    let data = try JSONSerialization.data(withJSONObject: rows)
    var seen = Set<String>()
    let items = try SourceContract.chapters(String(decoding: data, as: UTF8.self))
      .filter { seen.insert($0.id).inserted }
    guard !items.isEmpty || (!first && rows.isEmpty) else {
      throw SourceContractError.shape("没有可播放的章节，请稍后重试")
    }
    let raw = page["nextCursor"] as? String
    let cursor = raw?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? raw : nil
    return ChapterPage(items: items, cursor: cursor, stream: page["isStream"] as? Bool ?? false)
  }
}

struct Caption: Identifiable, Equatable {
  var id: Int
  var start: Double
  var end: Double
  var text: String

  static func parse(_ json: String) throws -> [Caption] {
    let root = try SourceContract.anyObject(json)
    if root is NSNull { return [] }
    guard let rows = root as? [[String: Any]] else { throw SourceContractError.shape("字幕格式不正确") }
    var cues: [Caption] = []
    for (i, row) in rows.enumerated() {
      guard let text = row["text"] as? String, !text.isEmpty,
            let ms = row["start"] as? NSNumber, ms.doubleValue >= 0 else { continue }
      let end = (row["end"] as? NSNumber)?.doubleValue ?? 0
      cues.append(Caption(id: i, start: ms.doubleValue / 1000, end: end / 1000, text: text))
    }
    cues.sort { $0.start < $1.start }
    for i in cues.indices where cues[i].end <= cues[i].start {
      cues[i].end = i+1 < cues.count ? cues[i+1].start : cues[i].start + 4
    }
    return cues
  }

  var lrc: String {
    let t = Int(min(start, 8640000) * 100)
    return String(format: "[%02d:%02d.%02d]", t / 6000, (t / 100) % 60, t % 100) + text
  }
}

extension Chapter {
  private var details: [String: Any] {
    guard let json = extraJSON else { return [:] }
    return (try? SourceContract.anyObject(json) as? [String: Any]) ?? [:]
  }

  var artistName: String? {
    let d = details
    return [d["artist"], d["anchor"]].compactMap { $0 as? String }.first { !$0.isEmpty }
  }

  var artworkURL: URL? {
    guard let text = details["cover"] as? String, let url = URL(string: text),
          ["https", "http"].contains(url.scheme?.lowercased() ?? "") else { return nil }
    return url
  }

  var liveHint: Bool {
    let d = details
    return (d["isLive"] as? Bool) == true || (d["live"] as? Bool) == true
  }
}

enum ListeningMode: String, CaseIterable {
  case sequential, shuffle, repeatAll
  var title: String {
    switch self {
    case .sequential: return "顺序播放"
    case .shuffle: return "随机播放"
    case .repeatAll: return "列表循环"
    }
  }
  var symbol: String {
    switch self {
    case .sequential: return "arrow.right"
    case .shuffle: return "shuffle"
    case .repeatAll: return "repeat"
    }
  }

  func forward(_ index: Int, count: Int) -> Int? {
    guard count > 0 else { return nil }
    if index + 1 < count { return index + 1 }
    return self == .repeatAll ? 0 : nil
  }
}

struct ChapterShuffle {
  private var remaining: [Int] = []
  private var history: [Int] = []
  private var count = 0

  mutating func next(after current: Int, count total: Int) -> Int? {
    if count != total {
      remaining = (0..<total).filter { $0 != current }.shuffled()
      count = total
      history = []
    }
    remaining.removeAll { $0 == current }
    guard let next = remaining.popLast() else { return nil }
    history.append(current)
    return next
  }

  mutating func previous(from current: Int) -> Int? {
    guard let previous = history.popLast() else { return nil }
    remaining.append(current)
    return previous
  }
}

extension Book {
  mutating func remapChapters(_ fresh: [Chapter], reset: Bool) {
    let old = chapters
    let indices = Dictionary(fresh.enumerated().map { ($1.id, $0) }, uniquingKeysWith: { a, _ in a })
    func newIndex(_ i: Int) -> Int? { old.indices.contains(i) ? indices[old[i].id] : nil }
    bookmarks = bookmarks.compactMap { mark in
      guard let i = newIndex(mark.chapterIndex) else { return nil }
      var copy = mark
      copy.chapterIndex = i
      return copy
    }
    if !reset, let i = newIndex(position.chapterIndex) {
      position.chapterIndex = i
      introSkippedChapter = newIndex(introSkippedChapter) ?? -1
    } else {
      position = PlaybackPosition()
      introSkippedChapter = -1
    }
    chapters = fresh
  }
}
