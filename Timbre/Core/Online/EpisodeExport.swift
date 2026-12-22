import Foundation
import UIKit

struct EpisodeExport {
  let book: Book
  let chapter: Chapter
  let program: SourceProgram?
  let insecure: Bool
  let sourceServer: WebDavServer?
  let target: WebDavServer?
  let destination: String
  let folder: String
  let bookmark: Data

  private func audio(in temp: URL) async throws -> URL {
    if let file = chapter.localFile { return AppPaths.url(for: file) }
    var remote = chapter.remoteURL
    var headers: [String: String] = [:]
    if let program {
      let segment = OnlineChapterFileCache.sourceSegment(sourceId: book.sourceId)
      let cached = OnlineChapterFileCache.file(source: segment, bookId: book.id, chapterId: chapter.id)
      if FileManager.default.fileExists(atPath: cached.path) { return CachedAudioAlias.playableURL(for: cached) }
      let stream = try await ExtensionSourceService.shared.audio(
        script: program, allowInsecure: insecure, bookId: book.remoteBookId ?? book.id,
        chapterId: chapter.id, extraJSON: chapter.extraJSON)
      remote = stream.url
      headers = stream.headers
    }
    guard let raw = remote, let url = URL(string: raw), ["http","https"].contains(url.scheme ?? ""),
          !chapter.liveHint, url.pathExtension.lowercased() != "m3u8" else {
      throw SourceEngineError.source("直播、HLS 或无效地址无法收藏为音频文件")
    }
    if let server = sourceServer {
      guard let base = URL(string: server.normalizedBase), base.host == url.host, base.port == url.port,
            base.scheme == url.scheme else { throw WebDavError.badURL }
      headers = WebDavClient.authHeaders(server: server, password: KeychainStore.get(account: server.id) ?? "")
    }
    let file = temp.appendingPathComponent("audio").appendingPathExtension(
      WebDavAudio.isAudio(raw.components(separatedBy: "?")[0]) ? url.pathExtension.lowercased() : "bin")
    let result = await ChapterDownloader.download(url: url, headers: headers, tmpURL: temp.appendingPathComponent("part"),
                                                  fileURL: file, onProgress: { _, _ in })
    if case .failed(_, let message) = result { throw SourceEngineError.source(message ?? "未能下载音频") }
    return file
  }

  private func fileExtension(_ file: URL) throws -> String {
    let handle = try FileHandle(forReadingFrom: file)
    defer { try? handle.close() }
    let head = [UInt8](try handle.read(upToCount: 32) ?? Data())
    guard head.count > 8, !head.starts(with: "#EXTM3U".utf8) else { throw SourceEngineError.source("无法保存播放清单") }
    if WebDavAudio.isAudio(file.lastPathComponent) { return file.pathExtension.lowercased() }
    if head.starts(with: "fLaC".utf8) { return "flac" }
    if head.starts(with: "OggS".utf8) { return "ogg" }
    if head.starts(with: "RIFF".utf8) { return "wav" }
    if head.dropFirst(4).starts(with: "ftyp".utf8) { return "m4a" }
    if head[0] == 255, head[1] & 246 == 240 { return "aac" }
    if head.starts(with: "ID3".utf8) || (head[0] == 255 && head[1] & 224 == 224) { return "mp3" }
    throw SourceEngineError.source("不支持的音频格式")
  }

  func save() async throws -> String {
    let fm = FileManager.default
    let temp = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
    try fm.createDirectory(at: temp, withIntermediateDirectories: true)
    defer { try? fm.removeItem(at: temp) }
    let file = try await audio(in: temp)
    let ext = try fileExtension(file)
    let password = target.flatMap { KeychainStore.get(account: $0.id) } ?? ""
    var root: URL
    var scoped = false
    if let target, let base = URL(string: target.normalizedBase) {
      root = base
      for component in folder.split(separator: "/") {
        guard component != "..", component != "." else { throw WebDavError.badURL }
        root.appendPathComponent(String(component), isDirectory: true)
      }
    } else if destination == "local" {
      root = AppPaths.ensure(AppPaths.documents.appendingPathComponent("收藏", isDirectory: true))
    } else if destination == "folder" {
      var stale = false
      root = try URL(resolvingBookmarkData: bookmark, options: [.withoutUI], relativeTo: nil, bookmarkDataIsStale: &stale)
      scoped = root.startAccessingSecurityScopedResource()
    } else { throw SourceEngineError.source("请长按文件夹重新选择位置") }
    defer { if scoped { root.stopAccessingSecurityScopedResource() } }
    var occupied: Set<String>
    if let target {
      let list = try await WebDavClient.list(url: root, server: target, password: password)
      occupied = Set(list.map { $0.name.lowercased() })
    } else { occupied = Set(try fm.contentsOfDirectory(atPath: root.path).map { $0.lowercased() }) }
    let raw = chapter.title.components(separatedBy: CharacterSet(charactersIn: "/\\:*?\"<>|").union(.controlCharacters))
      .joined(separator: "_").trimmingCharacters(in: .whitespacesAndNewlines)
    var base = String((raw.isEmpty ? "单集" : raw).prefix(72))
    while base.utf8.count > 180 { base.removeLast() }
    var stem = base
    var n = 1
    while [ext, "jpg", "lrc"].contains(where: { occupied.contains((stem + "." + $0).lowercased()) }) {
      n += 1
      stem = base + " (\(n))"
    }
    func put(_ local: URL, suffix: String) async throws {
      let destinationURL = root.appendingPathComponent(stem + "." + suffix)
      if let target {
        try await WebDavClient.createFile(local, at: destinationURL, server: target, password: password)
      } else { try fm.copyItem(at: local, to: destinationURL) }
    }
    try await put(file, suffix: ext)
    var misses: [String] = []
    do {
      var image: UIImage?
      if let url = chapter.artworkURL {
        let (file, _) = try await URLSession.shared.download(from: url)
        image = UIImage(contentsOfFile: file.path)
      } else if let cover = book.coverFile {
        image = UIImage(contentsOfFile: AppPaths.url(for: cover).path)
      }
      if let jpg = image?.jpegData(compressionQuality: 0.92) {
        let art = temp.appendingPathComponent("cover.jpg")
        try jpg.write(to: art)
        try await put(art, suffix: "jpg")
      }
    } catch { misses.append("封面") }
    if let program, program.meta.capabilities.contains("subtitles") {
      do {
        let cues = try await ExtensionSourceService.shared.subtitles(
          program: program, insecure: insecure, book: book, chapter: chapter)
        if !cues.isEmpty {
          let lrc = temp.appendingPathComponent("lyrics.lrc")
          try cues.map(\.lrc).joined(separator: "\n").write(to: lrc, atomically: true, encoding: .utf8)
          try await put(lrc, suffix: "lrc")
        }
      } catch { misses.append("歌词") }
    }
    return stem + "." + ext + (misses.isEmpty ? "" : "（未保存" + misses.joined(separator: "、") + "）")
  }
}
