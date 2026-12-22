import Foundation
import WebKit
import AVFoundation
import CryptoKit

// Each service owns an isolated web session. Only first-party cookies travel with API requests.
// Persist provider, opaque account fingerprint and item IDs, never expiring download URLs.
enum CloudService: String, Codable, CaseIterable, Identifiable {
  case quark, baidu, tianyi
  var id: String { rawValue }
  var title: String {
    switch self {
    case .quark: return "夸克网盘"
    case .baidu: return "百度网盘"
    case .tianyi: return "天翼云盘"
    }
  }
  var origin: String {
    switch self {
    case .quark: return "https://pan.quark.cn/"
    case .baidu: return "https://pan.baidu.com/"
    case .tianyi: return "https://cloud.189.cn/"
    }
  }
  var login: URL {
    URL(string: self == .tianyi ? origin + "api/portal/loginUrl.action?redirectURL=https://cloud.189.cn/web/main" : origin)!
  }
  var root: String {
    switch self {
    case .quark: return "0"
    case .baidu: return "/"
    case .tianyi: return "-11"
    }
  }
  var domains: [String] {
    switch self {
    case .quark: return ["quark.cn","uc.cn"]
    case .baidu: return ["baidu.com","baidupcs.com","bcebos.com"]
    case .tianyi: return ["189.cn","ctyunxs.cn","ctyun.cn","ctcdn.cn","chinatelecom.cn","telecomjs.com","tjtele.com"]
    }
  }
  func allows(_ url: URL) -> Bool {
    guard url.scheme == "https", let host = url.host?.lowercased(), (url.port ?? 443) == 443,
          url.user == nil, url.password == nil else { return false }
    return domains.contains { host == $0 || host.hasSuffix("." + $0) }
  }
  @MainActor private static var sessions = [CloudService: WKWebsiteDataStore]()
  @MainActor var session: WKWebsiteDataStore {
    if let current = Self.sessions[self] { return current }
    let store: WKWebsiteDataStore
    if #available(iOS 17, *) {
      let index = Self.allCases.firstIndex(of: self) ?? 0
      let identifier = UUID(uuidString: "CC8C1F04-0FC7-4544-961E-202F00E2B10\(index)")!
      store = WKWebsiteDataStore(forIdentifier: identifier)
    } else { store = .nonPersistent() }
    Self.sessions[self] = store
    return store
  }

  private typealias Object = [String: Any]
  private var denied: SourceContractError { .shape(title + "未登录或登录已失效，请从书架打开网盘重新登录") }

  @MainActor private func cookies(for url: URL) async -> [HTTPCookie] {
    guard allows(url), let host = url.host?.lowercased() else { return [] }
    let all = await session.httpCookieStore.allCookies()
    return all.filter {
      SourceSession.matches($0.domain, host: host) && ($0.expiresDate ?? .distantFuture) > Date()
    }
  }

  private func json(_ endpoint: String, _ query: [String: String] = [:], body: Object? = nil) async throws -> Object {
    guard var c = URLComponents(string: endpoint) else { throw denied }
    c.queryItems = query.map { URLQueryItem(name: $0.key, value: $0.value) }
    guard let url = c.url, allows(url) else { throw denied }
    let config = URLSessionConfiguration.ephemeral
    config.timeoutIntervalForResource = 45
    let jar = await cookies(for: url)
    guard !jar.isEmpty else { throw denied }
    for cookie in jar { config.httpCookieStorage?.setCookie(cookie) }
    let client = URLSession(configuration: config, delegate: CloudRedirects(service: self), delegateQueue: nil)
    defer { client.finishTasksAndInvalidate() }
    var request = URLRequest(url: url)
    request.setValue(origin, forHTTPHeaderField: "Referer")
    request.setValue("application/json", forHTTPHeaderField: "Accept")
    if let body {
      request.httpMethod = "POST"
      request.setValue("application/json", forHTTPHeaderField: "Content-Type")
      request.httpBody = try JSONSerialization.data(withJSONObject: body)
    }
    let (data, response) = try await client.data(for: request)
    guard let http = response as? HTTPURLResponse else { throw denied }
    if http.statusCode == 403 || http.statusCode == 429 { throw WebDavError.status(http.statusCode) }
    guard http.statusCode == 200, let result = try? JSONSerialization.jsonObject(with: data) as? Object else { throw denied }
    return result
  }

  private func field(_ value: Any?) -> String? {
    guard value is String || value is NSNumber else { return nil }
    return SourceContract.stringValue(value)
  }

  func user() async throws -> String {
    let key: String?
    switch self {
    case .quark:
      let info = try await json(origin + "account/info", ["fr":"pc","platform":"pc"])
      key = field((info["data"] as? Object)?["uid"])
    case .baidu:
      let info = try await json(origin + "api/loginStatus", ["clienttype":"0","app_id":"250528","web":"1"])
      key = field((info["login_info"] as? Object)?["uk"])
    case .tianyi:
      let info = try await json(origin + "api/open/user/getUserInfoForPortal.action")
      key = field(info["userId"] ?? info["account"] ?? info["loginName"])
    }
    guard let key, !key.isEmpty else { throw denied }
    return SHA256.hash(data: Data((id + ":" + key).utf8)).map { String(format:"%02x",$0) }.joined()
  }

  func list(_ folder: String) async throws -> [DriveItem] {
    var seen = Set<String>()
    var items = [DriveItem]()
    for page in 1...500 {
      try Task.checkCancellation()
      var rows: [Object] = []
      var expected: Int?
      switch self {
      case .quark:
        let j = try await json("https://drive-pc.quark.cn/1/clouddrive/file/sort",
          ["pr":"ucpro","fr":"pc","pdir_fid":folder,"_page":String(page),"_size":"100",
           "_fetch_total":"1","fetch_all_file":"1","_sort":"file_type:asc,file_name:asc"])
        guard let values = (j["data"] as? Object)?["list"] as? [Object] else { throw denied }
        rows = values
        expected = ((j["metadata"] as? Object)?["_total"] as? NSNumber)?.intValue
      case .baidu:
        let j = try await json(origin + "api/list", ["dir":folder,"order":"name","desc":"0","page":String(page),
          "num":"100","web":"1","clienttype":"0","app_id":"250528"])
        guard let values = j["list"] as? [Object] else { throw denied }
        rows = values
      case .tianyi:
        let j = try await json(origin + "api/open/file/listFiles.action",
          ["folderId":folder,"pageNum":String(page),"pageSize":"100","mediaType":"0","iconOption":"5",
           "orderBy":"lastOpTime","descending":"false"])
        guard let payload = j["fileListAO"] as? Object else { throw denied }
        expected = (payload["count"] as? NSNumber)?.intValue
        for var dir in payload["folderList"] as? [Object] ?? [] { dir["dir"] = true; rows.append(dir) }
        rows.append(contentsOf: payload["fileList"] as? [Object] ?? [])
      }
      let before = seen.count
      for row in rows {
        guard let id = field(row["fid"] ?? row["fs_id"] ?? row["id"]),
              let name = field(row["file_name"] ?? row["server_filename"] ?? row["name"]),
              !id.isEmpty, seen.insert(id).inserted else { continue }
        let isDir: Bool
        switch self {
        case .quark: isDir = row["file"] as? Bool == false
        case .baidu: isDir = field(row["isdir"]) == "1"
        case .tianyi: isDir = row["dir"] as? Bool == true
        }
        guard isDir || WebDavAudio.isAudio(name) else { continue }
        let next = self == .baidu && isDir ? field(row["path"]) ?? (folder as NSString).appendingPathComponent(name) : id
        items.append(DriveItem(id: id, title: name, folder: isDir ? next : nil))
      }
      if expected.map({ seen.count >= $0 }) ?? (rows.count < 100) {
        return items.sorted {
          if ($0.folder == nil) != ($1.folder == nil) { return $0.folder != nil }
          return NaturalSort.compare($0.title, $1.title) == .orderedAscending
        }
      }
      if before == seen.count { break }
    }
    throw SourceContractError.shape("网盘目录返回不完整，请稍后重试")
  }

  func resolve(id: String, account: String) async throws -> AVURLAsset {
    let identity = try await user()
    guard identity == account else { throw SourceContractError.shape("请切换回添加此书时的网盘账号") }
    let raw: String?
    switch self {
    case .quark:
      let j = try await json("https://drive-pc.quark.cn/1/clouddrive/file/download",
                             ["pr":"ucpro","fr":"pc"], body: ["fids":[id]])
      raw = (j["data"] as? [Object])?.first?["download_url"] as? String
    case .baidu:
      guard id.allSatisfy(\.isNumber) else { throw denied }
      let j = try await json(origin + "api/filemetas",
        ["fsids":"[\(id)]","dlink":"1","web":"1","clienttype":"0","app_id":"250528"])
      let row = ((j["info"] ?? j["list"]) as? [Object])?.first
      guard field(row?["fs_id"]) == id else { throw denied }
      if let link = row?["dlink"] as? String, !link.isEmpty { raw = link }
      else if let path = row?["path"] as? String {
        var c = URLComponents(string: "https://d.pcs.baidu.com/rest/2.0/pcs/file")!
        c.queryItems = [URLQueryItem(name:"method",value:"download"), URLQueryItem(name:"app_id",value:"250528"),
                        URLQueryItem(name:"path",value:path)]
        raw = c.url?.absoluteString
      } else { raw = nil }
    case .tianyi:
      let j = try await json(origin + "api/open/file/getFileDownloadUrl.action", ["fileId":id])
      raw = j["fileDownloadUrl"] as? String
    }
    guard let raw, var components = URLComponents(string: raw.hasPrefix("//") ? "https:" + raw : raw) else {
      throw SourceContractError.audio("网盘没有返回播放地址，请检查文件权限")
    }
    if components.scheme == "http" { components.scheme = "https" }
    guard let url = components.url, allows(url) else { throw SourceContractError.audio("网盘返回的播放地址不在允许的域名内") }
    let jar = await cookies(for: url)
    return AVURLAsset(url: url, options: [AVURLAssetHTTPCookiesKey: jar,
                      "AVURLAssetHTTPHeaderFieldsKey": ["Referer":origin]])
  }
}

private final class CloudRedirects: NSObject, URLSessionTaskDelegate {
  let service: CloudService
  init(service: CloudService) { self.service = service }
  func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                  newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
    guard let url = request.url, service.allows(url), url.host == response.url?.host else { completionHandler(nil); return }
    completionHandler(request)
  }
}

struct DriveItem: Identifiable, Hashable {
  let id: String
  let title: String
  let folder: String?
}
