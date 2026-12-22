import SwiftUI
import UniformTypeIdentifiers

final class PodcastSubscriptions: ObservableObject {
  @Published var feeds: [PodcastFeed] = [] {
    didSet {
      if let data = try? JSONEncoder().encode(feeds) { UserDefaults.standard.set(data, forKey: "podcasts.v1") }
    }
  }
  init() {
    if let data = UserDefaults.standard.data(forKey: "podcasts.v1"),
       let items = try? JSONDecoder().decode([PodcastFeed].self, from: data) { feeds = items }
  }
  func add(_ feed: PodcastFeed) {
    if !feeds.contains(where: { $0.id == feed.id }) { feeds.append(feed) }
  }
}

struct PodcastLibrary: View {
  @Environment(\.dismiss) private var dismiss
  @EnvironmentObject private var app: AppState
  @ObservedObject var subscriptions: PodcastSubscriptions
  @State private var query = ""
  @State private var folder = ""
  @State private var results = [PodcastFeed]()
  @State private var importing = false
  @State private var message = ""
  @State private var busy = false
  @State private var local = [String: PodcastXML]()
  @State private var pending: PodcastFeed?
  @State private var selected = Set<String>()
  @State private var editing = false

  var body: some View {
    NavigationStack {
      List {
        Section("播客目录与订阅") {
          TextField("节目名称或 RSS / Atom / OPML 链接", text: $query)
            .autocorrectionDisabled().textInputAutocapitalization(.never)
            .onSubmit { lookup() }
          HStack {
            Button("搜索或导入") { lookup() }.disabled(busy)
            Spacer()
            Button("从文件导入") { importing = true }
          }.buttonStyle(.borderless)
          TextField("订阅文件夹（可不填）", text: $folder)
          if busy { ProgressView() }
          if !message.isEmpty { Text(message).font(.footnote).foregroundStyle(.secondary) }
        }
        if !results.isEmpty {
          Section("搜索结果") {
            ForEach(results) { feed in
              Button { pending = feed } label: { Label(feed.title, systemImage: "plus.circle") }
            }
          }
        }
        if editing {
          Section {
            Button("移至「" + (folder.isEmpty ? "未分组" : folder) + "」") {
              for i in subscriptions.feeds.indices where selected.contains(subscriptions.feeds[i].id) {
                subscriptions.feeds[i].folder = folder
              }
              selected.removeAll()
              editing = false
            }.disabled(selected.isEmpty)
          }
        }
        ForEach(Array(Set(subscriptions.feeds.map(\.folder))).sorted(), id: \.self) { key in
          Section(key.isEmpty ? "未分组" : key) {
            ForEach(subscriptions.feeds.filter { $0.folder == key }) { feed in
              row(feed)
            }
          }
        }
      }
      .navigationTitle("播客与 RSS")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } }
        ToolbarItem(placement: .primaryAction) { Button(editing ? "完成" : "批量整理") { editing.toggle() } }
      }
      .fileImporter(isPresented: $importing, allowedContentTypes: [.data]) { result in
        do {
          let url = try result.get()
          let scoped = url.startAccessingSecurityScopedResource()
          defer { if scoped { url.stopAccessingSecurityScopedResource() } }
          let parsed = try PodcastFeed.parseFile(url)
          consume(parsed, url: parsed.selfLink)
        } catch { message = error.localizedDescription }
      }
      .confirmationDialog("添加订阅", isPresented: Binding(get: { pending != nil }, set: { if !$0 { pending = nil } }),
                          presenting: pending) { feed in
        Button("订阅到当前文件夹") { var copy = feed; copy.folder = folder; subscriptions.add(copy); results = [] }
        Button("取消", role: .cancel) {}
      } message: { feed in Text(feed.title) }
    }
  }

  @ViewBuilder private func row(_ feed: PodcastFeed) -> some View {
    if editing {
      Button {
        if !selected.insert(feed.id).inserted { selected.remove(feed.id) }
      } label: { Label(feed.title, systemImage: selected.contains(feed.id) ? "checkmark.circle.fill" : "circle") }
    } else {
      NavigationLink {
        PodcastDetail(feed: feed, subscriptions: subscriptions, document: local[feed.id])
      } label: {
        Label(feed.title, systemImage: feed.enabled ? "dot.radiowaves.left.and.right" : "pause.circle")
      }
      .swipeActions {
        Button("取消订阅", role: .destructive) { subscriptions.feeds.removeAll { $0.id == feed.id } }
        Button(feed.enabled ? "停用" : "启用") {
          if let i = subscriptions.feeds.firstIndex(where: { $0.id == feed.id }) { subscriptions.feeds[i].enabled.toggle() }
        }.tint(.blue)
      }
    }
  }

  private func consume(_ document: PodcastXML, url: String?) {
    if !document.subscriptions.isEmpty {
      for var feed in document.subscriptions {
        if !folder.isEmpty { feed.folder = folder }
        subscriptions.add(feed)
      }
      message = "已读取 \(document.subscriptions.count) 个订阅，重复地址自动跳过"
      return
    }
    let id = url ?? "file-" + UUID().uuidString
    let feed = PodcastFeed(id: id, title: document.title.isEmpty ? "播客" : document.title, folder: folder)
    local[id] = document
    if url == nil {
      PodcastDetail.storeOffline(document, id: id)
    }
    subscriptions.add(feed)
    message = "已添加订阅，在节目详情中可加入书架"
  }

  private func lookup() {
    let value = query.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !busy, !value.isEmpty else { return }
    busy = true; results = []; message = ""
    Task { @MainActor in
      defer { busy = false }
      do {
        if PodcastFeed.web(value) != nil { consume(try await PodcastFeed.fetch(value), url: value) }
        else {
          results = try await PodcastFeed.search(value)
          if results.isEmpty { message = "未找到节目" }
        }
      } catch { message = error.localizedDescription }
    }
  }
}

struct PodcastDetail: View {
  let feed: PodcastFeed
  @ObservedObject var subscriptions: PodcastSubscriptions
  @EnvironmentObject private var app: AppState
  @EnvironmentObject private var library: LibraryStore
  @State var document: PodcastXML?
  @State private var message = ""
  @State private var loading = false
  private var current: PodcastFeed { subscriptions.feeds.first { $0.id == feed.id } ?? feed }
  private var book: Book? { library.books.first { $0.isPodcast && $0.remoteBookId == feed.id } }
  private var episodes: [Chapter] {
    let items = document?.episodes ?? []
    return current.reversed ? Array(items.reversed()) : items
  }

  static func storeOffline(_ xml: PodcastXML, id: String) {
    if let data = try? JSONEncoder().encode(xml.episodes) {
      UserDefaults.standard.set(data, forKey: "podcast.offline." + id)
    }
  }

  var body: some View {
    List {
      Section {
        if loading { ProgressView() }
        if !message.isEmpty { Text(message).foregroundStyle(.secondary) }
        Button(current.reversed ? "改为原始顺序" : "倒序显示") {
          if let i = subscriptions.feeds.firstIndex(where: { $0.id == feed.id }) {
            subscriptions.feeds[i].reversed.toggle()
          }
        }
        Button(book == nil ? "加入书架" : "更新书架章节") { save() }.disabled(episodes.isEmpty || loading)
      }
      Section("共 \(episodes.count) 集") {
        ForEach(episodes) { chapter in Text(chapter.title) }
      }
    }
    .navigationTitle(feed.title)
    .toolbar { Button("刷新") { Task { await load() } }.disabled(loading) }
    .task { if document == nil { await load() } }
  }

  @MainActor private func load() async {
    guard !loading else { return }
    loading = true
    defer { loading = false }
    do {
      if feed.id.hasPrefix("file-") {
        let parsed = PodcastXML()
        parsed.episodes = try JSONDecoder().decode([Chapter].self, from: UserDefaults.standard.data(forKey: "podcast.offline." + feed.id) ?? Data())
        document = parsed
      } else { document = try await PodcastFeed.fetch(feed.id) }
      message = ""
    } catch { message = error.localizedDescription }
  }

  private func save() {
    guard let document, !episodes.isEmpty else { return }
    if var existing = book {
      if app.player.bookId == existing.id { app.player.flush(); app.player.stop(); existing = book ?? existing }
      existing.remapChapters(episodes, reset: false)
      library.update(existing)
      message = "已更新书架"
    } else {
      let item = Book(title: feed.title, author: document.author, kind: .podcast,
                      chapters: episodes, sourceName: "播客", remoteBookId: feed.id)
      library.add(item)
      app.cacheCover(bookId: item.id, remote: document.cover)
      message = "已加入书架"
    }
  }
}
