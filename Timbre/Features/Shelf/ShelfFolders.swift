import SwiftUI

extension Notification.Name {
  static let davPinned = Notification.Name("timbre.dav.pin")
  static let davPlay = Notification.Name("timbre.dav.play")
}

struct DavEntry: Identifiable, Codable {
  let server: String
  let title: String
  let address: String
  var id: String { server + "/" + address }
  static var all: [DavEntry] {
    get { (try? JSONDecoder().decode([DavEntry].self, from: UserDefaults.standard.data(forKey: "dav.pins") ?? Data())) ?? [] }
    set {
      UserDefaults.standard.set(try? JSONEncoder().encode(newValue), forKey: "dav.pins")
      NotificationCenter.default.post(name: .davPinned, object: nil)
    }
  }
  static func pin(_ entry: DavEntry) { all = all.filter { $0.id != entry.id } + [entry] }
}

final class ShelfFolders: ObservableObject {
  @Published var current = ""
  @Published var entries = DavEntry.all
  @Published var names: [String] = UserDefaults.standard.stringArray(forKey: "shelf.names") ?? [] {
    didSet { UserDefaults.standard.set(names, forKey: "shelf.names") }
  }
  @Published var contents: [String: String] = UserDefaults.standard.dictionary(forKey: "shelf.groups") as? [String: String] ?? [:] {
    didSet { UserDefaults.standard.set(contents, forKey: "shelf.groups") }
  }
  func reloadEntries() { entries = DavEntry.all }
  func move(_ ids: [String], to name: String) {
    var copy = contents
    for id in ids { copy[id] = name.isEmpty ? nil : name }
    contents = copy
  }
}

struct FolderStrip: View {
  @ObservedObject var folders: ShelfFolders
  @EnvironmentObject private var library: LibraryStore
  var onOpen: (DavEntry) -> Void

  var body: some View {
    if !folders.names.isEmpty || !folders.entries.isEmpty {
      ScrollView(.horizontal, showsIndicators: false) {
        HStack {
          ForEach([""] + folders.names, id: \.self) { name in
            Button { folders.current = name } label: {
              Label(name.isEmpty ? "全部" : name, systemImage: name.isEmpty ? "books.vertical" : "folder")
            }
            .buttonStyle(.bordered)
            .tint(name == folders.current ? AppColor.primary : .secondary)
            .dropDestination(for: String.self) { ids, _ in
              let known = ids.filter { library.book(withId: $0) != nil }
              folders.move(known, to: name)
              return !known.isEmpty
            }
          }
          ForEach(folders.entries) { entry in
            Button { onOpen(entry) } label: { Label(entry.title, systemImage: "network") }
              .buttonStyle(.bordered)
              .contextMenu {
                Button("取消固定", role: .destructive) { DavEntry.all = DavEntry.all.filter { $0.id != entry.id } }
              }
          }
        }.padding(.horizontal)
      }.padding(.top, 6)
    }
  }
}

struct OrganizeBooks: View {
  @ObservedObject var folders: ShelfFolders
  @ObservedObject var library: LibraryStore
  @Environment(\.dismiss) private var dismiss
  @State private var name = ""
  @State private var selection = Set<String>()
  private var trimmed: String { name.trimmingCharacters(in: .whitespacesAndNewlines) }

  var body: some View {
    NavigationStack {
      List {
        Section {
          HStack {
            TextField("新文件夹名称", text: $name)
            Button("创建") { folders.names.append(trimmed); name = "" }
              .disabled(trimmed.isEmpty || folders.names.contains(trimmed))
          }
          ForEach(folders.names, id: \.self) { folder in
            HStack {
              Label(folder, systemImage: "folder")
              Spacer()
              Text(String(folders.contents.values.filter { $0 == folder }.count)).foregroundStyle(.secondary)
            }
            .swipeActions {
              Button("解散", role: .destructive) {
                folders.contents = folders.contents.filter { $0.value != folder }
                folders.names.removeAll { $0 == folder }
                if folders.current == folder { folders.current = "" }
              }
            }
            .contextMenu {
              ForEach(folders.names.filter { $0 != folder }, id: \.self) { target in
                Button("合并到 " + target) {
                  folders.move(folders.contents.filter { $0.value == folder }.map(\.key), to: target)
                  folders.names.removeAll { $0 == folder }
                  if folders.current == folder { folders.current = target }
                }
              }
            }
          }
        } header: { Text("文件夹") } footer: { Text("长按文件夹合并，左滑解散。书籍和音频仍保留在书架。") }
        Section("选择书籍") {
          ForEach(library.books) { book in
            Button {
              if !selection.insert(book.id).inserted { selection.remove(book.id) }
            } label: {
              HStack {
                Label(book.title, systemImage: selection.contains(book.id) ? "checkmark.circle.fill" : "circle")
                Spacer()
                Text(folders.contents[book.id] ?? "").font(.caption)
              }
            }
          }
        }
      }
      .navigationTitle("整理书架")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("完成") { dismiss() } }
        ToolbarItem(placement: .primaryAction) {
          Menu("移动 \(selection.count) 本") {
            ForEach([""] + folders.names, id: \.self) { target in
              Button(target.isEmpty ? "移出文件夹" : target) {
                folders.move(Array(selection), to: target)
                selection.removeAll()
              }
            }
          }.disabled(selection.isEmpty)
        }
      }
    }
  }
}
