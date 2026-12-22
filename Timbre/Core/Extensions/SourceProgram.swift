import Foundation

struct SourceProgram {
  let text: String
  let package: String
  let meta: ExtensionSourceMeta
  var paging: PagingOptions? {
    meta.capabilities.contains("chapterPaging") ? (meta.chapterPagingOptions ?? PagingOptions()) : nil
  }
  var account: String { SourceSession.key(package: package, source: meta.id) }
}

extension ExtensionSourceService {
  func page(program: SourceProgram, insecure: Bool, book: String, extra: String?,
            number: Int = 1, cursor: String? = nil) async throws -> ChapterPage {
    var params = Self.extraParams(extra)
    params["bookId"] = book
    params["size"] = program.paging?.size ?? 0
    params["page"] = number
    params["cursor"] = cursor
    let json = try await run(script: program, allowInsecure: insecure, stage: "chapters", params: params)
    return try ChapterPage.parse(json, size: program.paging?.size, first: number == 1)
  }

  func subtitles(program: SourceProgram, insecure: Bool, book: Book, chapter: Chapter) async throws -> [Caption] {
    guard program.meta.capabilities.contains("subtitles") else { return [] }
    var params = Self.extraParams(chapter.extraJSON)
    params["bookId"] = book.remoteBookId ?? book.id
    params["chapterId"] = chapter.id
    let json = try await run(script: program, allowInsecure: insecure, stage: "subtitles", params: params)
    return try Caption.parse(json)
  }
}

// Cursor values are scoped to the current session. Never include them in a backup.
struct ChapterCursor: Equatable {
  var number: Int
  var next: String?
  var stream: Bool
  init(_ page: ChapterPage, number: Int = 1) {
    self.number = number
    next = page.cursor
    stream = page.stream
  }
}
