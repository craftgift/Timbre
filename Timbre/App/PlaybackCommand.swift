import Foundation
import AppIntents

enum PlaybackCommand: String, AppEnum, CaseIterable {
  case previous, toggle, next
  static var typeDisplayRepresentation: TypeDisplayRepresentation = "播放操作"
  static var caseDisplayRepresentations: [Self: DisplayRepresentation] = [
    .previous: "上一集", .toggle: "播放或暂停", .next: "下一集"
  ]

  var link: URL { URL(string: "timbre-playback://control/" + rawValue)! }

  #if !WIDGET_EXTENSION
  @MainActor func perform(in app: AppState, foreground: Bool) {
    let player = app.player
    if player.currentBook == nil {
      let candidates = app.library.books.filter { !$0.chapters.isEmpty && ($0.lastPlayedAt != nil || $0.position.isStarted) }
      guard let last = candidates.max(by: {
        ($0.lastPlayedAt ?? $0.position.updatedAt ?? .distantPast) <
          ($1.lastPlayedAt ?? $1.position.updatedAt ?? .distantPast)
      }) else {
        if foreground { app.showToast("请先从书架播放一本书") }
        return
      }
      player.open(last, chapterIndex: last.position.chapterIndex, autoplay: false)
    }
    switch self {
    case .previous: player.previousChapter(autoplay: true)
    case .toggle: player.togglePlayPause()
    case .next: player.nextChapter(autoplay: true)
    }
    if foreground { app.showPlayer = true }
  }
  #endif
}

// AudioPlaybackIntent runs in the containing app, including when launched by the widget.
@available(iOS 17.0, *)
struct TimbrePlaybackIntent: AudioPlaybackIntent {
  static var title: LocalizedStringResource = "控制提莫听书"
  static var isDiscoverable: Bool { false }
  @Parameter(title: "操作") var command: PlaybackCommand

  init() {}
  init(_ command: PlaybackCommand) { self.command = command }

  @MainActor func perform() async throws -> some IntentResult {
    #if !WIDGET_EXTENSION
    command.perform(in: AppState.shared, foreground: false)
    #endif
    return .result()
  }
}
