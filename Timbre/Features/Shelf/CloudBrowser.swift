import SwiftUI
import WebKit

struct DriveLocation: Codable, Hashable, Identifiable {
  var service: CloudService
  var account = ""
  var folder: String
  var title: String
  var id: String { [service.id, account, folder].joined(separator: ":") }

  static var pinned: [DriveLocation] {
    get { (try? JSONDecoder().decode([Self].self, from: UserDefaults.standard.data(forKey: "drives.pins") ?? Data())) ?? [] }
    set { UserDefaults.standard.set(try? JSONEncoder().encode(newValue), forKey: "drives.pins") }
  }
}

struct CloudBrowser: View {
  let location: DriveLocation
  let play: (Book, Int) -> Void
  @EnvironmentObject private var library: LibraryStore
  @EnvironmentObject private var app: AppState
  @Environment(\.dismiss) private var dismiss
  @State private var path: [DriveLocation] = []
  @State private var account = ""
  @State private var entries = [DriveItem]()
  @State private var problem = ""
  @State private var loading = false
  @State private var login = false
  @State private var retry = 0
  private var service: CloudService { location.service }
  private var current: DriveLocation { path.last ?? location }
  private var audio: [DriveItem] { entries.filter { $0.folder == nil } }

  var body: some View {
    NavigationStack {
      List {
        if loading { ProgressView("正在读取网盘…") }
        if !problem.isEmpty {
          Text(problem).foregroundStyle(.secondary)
          Button("前往" + service.title + "登录") { login = true }
          Button("重试") { retry += 1 }
        } else if !loading {
          Section {
            Button {
              var pin = current
              pin.account = account
              DriveLocation.pinned = DriveLocation.pinned.filter { $0.id != pin.id } + [pin]
              dismiss()
            } label: { Label("将此目录固定到书架菜单", systemImage: "pin") }
          }
          if entries.isEmpty { Text("没有子文件夹或可播放的音频") }
          ForEach(entries) { item in
            Button {
              if let folder = item.folder {
                path.append(DriveLocation(service: service, account: account, folder: folder, title: item.title))
              } else { select(item) }
            } label: { Label(item.title, systemImage: item.folder == nil ? "waveform" : "folder") }
          }
        }
      }
      .navigationTitle(current.title).navigationBarTitleDisplayMode(.inline)
      .toolbar {
        ToolbarItem(placement: .cancellationAction) {
          Button(path.isEmpty ? "关闭" : "返回") { if path.isEmpty { dismiss() } else { path.removeLast() } }
        }
        ToolbarItem(placement: .primaryAction) {
          Menu {
            Button("登录") { login = true }
            Button("刷新") { retry += 1 }
            if DriveLocation.pinned.contains(where: { $0.id == location.id }) {
              Button("取消固定") {
                DriveLocation.pinned = DriveLocation.pinned.filter { $0.id != location.id }
                dismiss()
              }
            }
            Button("退出登录", role: .destructive) {
              Task { @MainActor in
                if app.player.currentBook?.kind == .cloud && app.player.currentBook?.sourceId == service.id {
                  app.player.flush(); app.player.stop()
                }
                await service.session.removeData(ofTypes: WKWebsiteDataStore.allWebsiteDataTypes(), modifiedSince: .distantPast)
                path = []; entries = []; account = ""; problem = "已退出登录"
              }
            }
          } label: { Image(systemName: "ellipsis.circle") }
        }
      }
      .sheet(isPresented: $login, onDismiss: { retry += 1 }) {
        NavigationStack {
          DriveLogin(service: service)
            .navigationTitle(service.login.host ?? service.title).navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("返回网盘") { login = false } }
        }
      }
      .task(id: current.id + "#\(retry)") { await reload() }
    }
  }

  @MainActor private func reload() async {
    let target = current
    loading = true
    problem = ""
    entries = []
    defer { if !Task.isCancelled { loading = false } }
    do {
      let user = try await service.user()
      try Task.checkCancellation()
      guard target.account.isEmpty || target.account == user else {
        problem = "当前账号与固定目录不符，请切换账号"
        return
      }
      let list = try await service.list(target.folder)
      try Task.checkCancellation()
      account = user
      entries = list
    } catch { if !Task.isCancelled { problem = error.localizedDescription } }
  }

  private func select(_ item: DriveItem) {
    let tracks = audio
    guard let index = tracks.firstIndex(where: { $0.id == item.id }) else { return }
    let chapters = tracks.map { Chapter(id: $0.id, title: WebDavAudio.chapterTitle($0.title)) }
    var book: Book
    if var old = library.books.first(where: {
      $0.kind == .cloud && $0.sourceId == service.id && $0.sourceExtraJSON == account && $0.remoteBookId == current.folder
    }) {
      if app.player.bookId == old.id { app.player.flush(); app.player.stop(); old = library.book(withId: old.id) ?? old }
      old.remapChapters(chapters, reset: false)
      library.update(old)
      book = old
    } else {
      book = Book(title: current.title, kind: .cloud, chapters: chapters,
                  sourceId: service.id, sourceName: service.title, remoteBookId: current.folder, sourceExtraJSON: account)
      library.add(book)
    }
    dismiss()
    play(book, index)
  }
}

private struct DriveLogin: UIViewRepresentable {
  let service: CloudService
  final class Delegate: NSObject, WKNavigationDelegate {
    let service: CloudService
    init(_ service: CloudService) { self.service = service }
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
      guard let url = navigationAction.request.url, url.scheme == "https",
            navigationAction.targetFrame?.isMainFrame != true || service.allows(url) else {
        decisionHandler(.cancel)
        return
      }
      decisionHandler(.allow)
    }
  }
  func makeCoordinator() -> Delegate { Delegate(service) }
  func makeUIView(context: Context) -> WKWebView {
    let config = WKWebViewConfiguration()
    config.websiteDataStore = service.session
    config.defaultWebpagePreferences.preferredContentMode = .desktop
    let browser = WKWebView(frame: .zero, configuration: config)
    browser.navigationDelegate = context.coordinator
    browser.load(URLRequest(url: service.login))
    return browser
  }
  func updateUIView(_ view: WKWebView, context: Context) {}
}
