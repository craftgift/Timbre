import Foundation
import CryptoKit

enum SourceSession {
  private struct Cookie: Codable {
    var name: String
    var value: String
    var domain: String
    var path: String
    var expires: Date?

    var native: HTTPCookie? {
      var data: [HTTPCookiePropertyKey: Any] = [
        .name: name, .value: value, .domain: domain, .path: path, .secure: "TRUE"
      ]
      if let expires { data[.expires] = expires }
      return HTTPCookie(properties: data)
    }
  }

  private struct Session: Codable {
    var fingerprint: Data
    var host: String
    var cookies: [Cookie]
  }

  static func key(package: String, source: String) -> String { "jdr/\(package)/\(source)" }
  static func clear(package: String, source: String) {
    KeychainStore.remove(account: key(package: package, source: source))
  }

  static func matches(_ domain: String, host: String) -> Bool {
    let d = domain.lowercased()
    return d == host || (d.hasPrefix(".") && (host == d.dropFirst() || host.hasSuffix(d)))
  }

  static func store(_ cookies: [HTTPCookie], login: URL, program: SourceProgram) throws {
    guard let host = login.host?.lowercased(), login.scheme == "https" else {
      throw SourceEngineError.source("登录地址需要 HTTPS")
    }
    let accepted = cookies.filter { matches($0.domain, host: host) }.map {
      Cookie(name: $0.name, value: $0.value, domain: $0.domain, path: $0.path, expires: $0.expiresDate)
    }
    guard !accepted.isEmpty else { throw SourceEngineError.source("尚未取得该站点的登录状态") }
    let state = Session(fingerprint: Data(SHA256.hash(data: Data(program.text.utf8))), host: host, cookies: accepted)
    let encoded = try JSONEncoder().encode(state).base64EncodedString()
    KeychainStore.set(encoded, account: program.account)
    guard KeychainStore.get(account: program.account) == encoded else {
      throw SourceEngineError.source("无法写入钥匙串，请检查应用签名")
    }
  }

  static func load(_ program: SourceProgram, for url: URL) -> [HTTPCookie] {
    guard program.meta.capabilities.contains("login"), url.scheme == "https", let host = url.host?.lowercased(),
          let text = KeychainStore.get(account: program.account),
          let data = Data(base64Encoded: text),
          let state = try? JSONDecoder().decode(Session.self, from: data),
          state.fingerprint == Data(SHA256.hash(data: Data(program.text.utf8))) else { return [] }
    return state.cookies.filter {
      matches($0.domain, host: host) && matches($0.domain, host: state.host)
        && ($0.expires ?? .distantFuture) > Date()
    }.compactMap(\.native)
  }
}
