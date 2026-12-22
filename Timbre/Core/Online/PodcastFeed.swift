import Foundation

struct PodcastFeed: Codable, Identifiable, Hashable {
  var id: String
  var title: String
  var folder: String = ""
  var enabled: Bool = true
  var reversed: Bool = false

  static func web(_ value: String?, base: URL? = nil) -> URL? {
    guard let value, !value.isEmpty, let url = URL(string: value, relativeTo: base)?.absoluteURL,
          let scheme = url.scheme?.lowercased(), ["https","http"].contains(scheme),
          url.host != nil, url.user == nil, url.password == nil else { return nil }
    return url
  }

  static func fetch(_ address: String) async throws -> PodcastXML {
    guard let url = web(address) else { throw SourceContractError.shape("请输入 HTTP(S) 订阅地址") }
    let (file, response) = try await URLSession.shared.download(from: url)
    defer { try? FileManager.default.removeItem(at: file) }
    guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
      throw SourceContractError.shape("无法下载订阅，请检查地址")
    }
    return try parseFile(file, base: response.url ?? url)
  }

  static func parseFile(_ file: URL, base: URL? = nil) throws -> PodcastXML {
    guard (try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0) <= 16 * 1024 * 1024 else {
      throw SourceContractError.shape("订阅文件超过 16 MB")
    }
    return try PodcastXML.read(Data(contentsOf: file), base: base)
  }

  static func search(_ query: String) async throws -> [PodcastFeed] {
    var c = URLComponents(string: "https://itunes.apple.com/search")!
    c.queryItems = [URLQueryItem(name: "term", value: query), URLQueryItem(name: "media", value: "podcast"),
                    URLQueryItem(name: "limit", value: "30"), URLQueryItem(name: "country", value: Locale.current.region?.identifier ?? "CN")]
    guard let url = c.url else { return [] }
    let (data, _) = try await URLSession.shared.data(from: url)
    let json = try JSONSerialization.jsonObject(with: data) as? [String: Any]
    var seen = Set<String>()
    return (json?["results"] as? [[String: Any]] ?? []).compactMap { row in
      guard let link = web(row["feedUrl"] as? String), seen.insert(link.absoluteString).inserted else { return nil }
      return PodcastFeed(id: link.absoluteString, title: row["collectionName"] as? String ?? link.host ?? "播客")
    }
  }
}

final class PodcastXML: NSObject, XMLParserDelegate {
  var title = ""
  var author = ""
  var cover = ""
  var selfLink: String?
  var subscriptions: [PodcastFeed] = []
  var episodes: [Chapter] = []
  private var base: URL?
  private var paths = [String]()
  private var text = ""
  private var groups = [String]()
  private var inEpisode = false
  private var name = "", media = "", guid = "", artwork = ""
  private var length: Double = 0
  private var seen = Set<String>()

  static func read(_ data: Data, base: URL?) throws -> PodcastXML {
    let result = PodcastXML()
    result.base = base
    let parser = XMLParser(data: data)
    parser.shouldResolveExternalEntities = false
    parser.delegate = result
    guard parser.parse(), !result.episodes.isEmpty || !result.subscriptions.isEmpty else {
      throw SourceContractError.shape("文件中没有找到可播放的 RSS、Atom 节目或 OPML 订阅")
    }
    return result
  }

  private func link(_ value: String?) -> String? { PodcastFeed.web(value, base: base)?.absoluteString }

  func parser(_ parser: XMLParser, didStartElement elementName: String, namespaceURI: String?,
              qualifiedName qName: String?, attributes a: [String: String] = [:]) {
    let tag = elementName.lowercased()
    paths.append(tag)
    text = ""
    if tag == "outline" {
      let label = a["title"] ?? a["text"] ?? ""
      if let url = link(a["xmlUrl"] ?? a["xmlurl"]), seen.insert(url).inserted {
        subscriptions.append(PodcastFeed(id: url, title: label.isEmpty ? url : label, folder: groups.last ?? ""))
      }
      groups.append(label)
    } else if tag == "item" || tag == "entry" {
      inEpisode = true
      name = ""; guid = ""; media = ""; length = 0; artwork = ""
    } else if ["itunes:image", "media:thumbnail"].contains(tag), let url = link(a["href"] ?? a["url"]) {
      if inEpisode { artwork = url } else { cover = url }
    } else if inEpisode && (tag == "enclosure" || tag == "media:content" ||
                             (tag == "link" && a["rel"] == "enclosure")) {
      if media.isEmpty, !(a["type"] ?? "").hasPrefix("image/") { media = link(a["url"] ?? a["href"]) ?? "" }
    } else if !inEpisode && (tag == "atom:link" || tag == "link") && a["rel"] == "self" {
      selfLink = link(a["href"])
    }
  }

  func parser(_ parser: XMLParser, foundCharacters string: String) { text += string }
  func parser(_ parser: XMLParser, foundCDATA CDATABlock: Data) { text += String(decoding: CDATABlock, as: UTF8.self) }
  func parser(_ parser: XMLParser, didEndElement elementName: String, namespaceURI: String?, qualifiedName qName: String?) {
    let tag = paths.popLast() ?? ""
    let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
    if tag == "outline" { _ = groups.popLast(); return }
    if !inEpisode {
      if tag == "title" && ["feed", "channel"].contains(paths.last ?? "") { title = value }
      if tag == "itunes:author" || (tag == "name" && paths.last == "author") { author = value }
      if tag == "url" && paths.last == "image" || tag == "logo" { cover = link(value) ?? cover }
      return
    }
    switch tag {
    case "title": name = value
    case "guid","id": guid = value
    case "itunes:duration":
      let seconds = value.split(separator: ":").reduce(0.0) { $0 * 60 + (Double($1) ?? 0) }
      if seconds.isFinite && seconds >= 0 && seconds <= 31536000 { length = seconds }
    case "item","entry":
      inEpisode = false
      let id = guid.isEmpty ? media : guid
      if !media.isEmpty, seen.insert(id).inserted {
        let extra = artwork.isEmpty ? nil : SourceContract.jsonText(["cover": artwork])
        episodes.append(Chapter(id: id, title: name.isEmpty ? "第 \(episodes.count+1) 集" : name,
                                remoteURL: media, duration: length, extraJSON: extra))
      }
    default: break
    }
  }
}
