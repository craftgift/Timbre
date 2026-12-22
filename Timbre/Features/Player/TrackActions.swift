import SwiftUI
import UniformTypeIdentifiers

struct LyricsView: View {
  let app: AppState
  @ObservedObject var player: PlaybackEngine
  let book: Book
  let chapter: Chapter
  @State private var rows: [Caption] = []
  @State private var note = "正在读取字幕…"
  private var active: Int? {
    rows.last(where: { $0.start <= player.position && player.position < $0.end })?.id
  }
  var body: some View {
    ScrollViewReader { scroll in
      ScrollView {
        LazyVStack(spacing: 18) {
          if rows.isEmpty { Text(note).foregroundStyle(.secondary) }
          ForEach(rows) { cue in
            Button {
              if !player.live { player.seek(to: cue.start) }
            } label: {
              Text(cue.text).multilineTextAlignment(.center)
                .font(cue.id == active ? .title3.bold() : .body)
                .foregroundColor(cue.id == active ? AppColor.primary : .secondary)
            }.id(cue.id)
          }
        }.padding(28)
      }
      .onChange(of: active) { id in
        if let id { withAnimation { scroll.scrollTo(id, anchor: .center) } }
      }
      .task(id: chapter.id) {
        guard let source = app.extensions.source(withId: book.sourceId),
              let program = app.extensions.scriptText(for: source) else { note = "接口源不可用"; return }
        do {
          let cues = try await ExtensionSourceService.shared.subtitles(
            program: program, insecure: source.allowInsecure, book: book, chapter: chapter)
          if !Task.isCancelled { rows = cues; note = "暂无歌词或字幕" }
        } catch { note = error.localizedDescription }
      }
    }
  }
}

struct TrackActions: View {
  let app: AppState
  @ObservedObject var player: PlaybackEngine
  @AppStorage("save.target") private var destination = ""
  @AppStorage("save.subfolder") private var subfolder = ""
  @AppStorage("save.bookmark") private var bookmark = Data()
  @State private var choose = false
  @State private var pickFolder = false
  @State private var busy = false

  var body: some View {
    HStack(spacing: 0) {
      Menu {
        ForEach(ListeningMode.allCases, id: \.rawValue) { mode in
          Button { player.selectMode(mode) } label: {
            Label(mode.title, systemImage: player.mode == mode ? "checkmark" : mode.symbol)
          }
        }
      } label: {
        Image(systemName: player.mode.symbol).frame(width: 38, height: 44)
      }.accessibilityLabel(player.mode.title)
      if !player.live && player.currentBook?.kind != .cloud {
        Group {
          if busy { ProgressView() } else { Image(systemName: "folder.badge.plus") }
        }
        .frame(width: 38, height: 44).contentShape(Rectangle())
        .gesture(LongPressGesture(minimumDuration: 0.45).exclusively(before: TapGesture()).onEnded { value in
          switch value {
          case .first: choose = true
          case .second: if destination.isEmpty { choose = true } else { save() }
          }
        })
        .accessibilityLabel("收藏单集").accessibilityAddTraits(.isButton)
        .accessibilityAction { if destination.isEmpty { choose = true } else { save() } }
        .accessibilityAction(named: "更改收藏目录") { choose = true }
        .disabled(busy)
      }
    }
    .sheet(isPresented: $choose) {
      NavigationStack {
        List {
          Section("本地") {
            Button("我的 iPhone / Timbre / 收藏") {
              destination = "local"; choose = false; save()
            }
            Button("选择其他文件夹…") { pickFolder = true }
          }
          Section("WebDAV") {
            if app.webdav.servers.isEmpty { Text("请先在偏好设置中添加服务器").foregroundStyle(.secondary) }
            else {
              TextField("子目录（留空使用服务器根目录）", text: $subfolder)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
              ForEach(app.webdav.servers) { server in
                Button(server.name) { destination = server.id; choose = false; save() }
              }
            }
          }
        }.navigationTitle("收藏到文件夹")
        .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { choose = false } } }
        .fileImporter(isPresented: $pickFolder, allowedContentTypes: [.folder]) { result in
          do {
            let folder = try result.get()
            let scoped = folder.startAccessingSecurityScopedResource()
            defer { if scoped { folder.stopAccessingSecurityScopedResource() } }
            bookmark = try folder.bookmarkData(options: .minimalBookmark, includingResourceValuesForKeys: nil, relativeTo: nil)
            destination = "folder"; choose = false; save()
          } catch { choose = false; app.showToast(error.localizedDescription) }
        }
      }
    }
  }

  private func save() {
    guard !busy, !player.live, let book = player.currentBook, let chapter = player.currentChapter else { return }
    let installed = app.extensions.enabledSources.first { $0.id == book.sourceId }
    let program = installed.flatMap { app.extensions.scriptText(for: $0) }
    let target = app.webdav.server(withId: destination)
    let original = book.webdavServerId.flatMap { app.webdav.server(withId: $0) }
    let request = EpisodeExport(book: book, chapter: chapter, program: program, insecure: installed?.allowInsecure ?? false,
      sourceServer: original, target: target, destination: destination, folder: subfolder, bookmark: bookmark)
    busy = true
    app.showToast("正在收藏「" + chapter.title + "」")
    Task { @MainActor in
      defer { busy = false }
      do {
        let saved = try await request.save()
        app.showToast("已收藏 " + saved)
      } catch { app.showToast("收藏失败：" + error.localizedDescription) }
    }
  }
}
