import SwiftUI
import WidgetKit
import AppIntents

private struct Entry: TimelineEntry { let date = Date() }

private struct ControlsProvider: TimelineProvider {
  func placeholder(in context: Context) -> Entry { Entry() }
  func getSnapshot(in context: Context, completion: @escaping (Entry) -> Void) { completion(Entry()) }
  func getTimeline(in context: Context, completion: @escaping (Timeline<Entry>) -> Void) {
    completion(Timeline(entries: [Entry()], policy: .never))
  }
}

private struct ControlsView: View {
  private var background: some View {
    LinearGradient(colors: [Color(red: 0.09, green: 0.20, blue: 0.19),
                            Color(red: 0.13, green: 0.31, blue: 0.31)],
                   startPoint: .leading, endPoint: .trailing)
  }
  @ViewBuilder private func control(_ command: PlaybackCommand, _ icon: String, _ label: String) -> some View {
    let symbol = Image(systemName: icon)
      .font(.system(size: command == .toggle ? 23 : 20, weight: .semibold))
      .frame(width: 60, height: 52)
      .background(.white.opacity(command == .toggle ? 0.22 : 0.08), in: Capsule())
    Group {
      if #available(iOS 17.0, *) {
        Button(intent: TimbrePlaybackIntent(command)) { symbol }.buttonStyle(.plain)
      } else {
        Link(destination: command.link) { symbol }
      }
    }.accessibilityLabel(Text(label))
  }

  private var content: some View {
    VStack(alignment: .leading, spacing: 12) {
      HStack {
        Label("提莫听书", systemImage: "waveform").font(.headline)
        Spacer()
        Text("Timbre").font(.caption.weight(.medium)).opacity(0.76)
      }
      HStack(spacing: 0) {
        Spacer()
        control(.previous, "backward.end.fill", "上一集")
        Spacer()
        control(.toggle, "playpause.fill", "播放或暂停")
        Spacer()
        control(.next, "forward.end.fill", "下一集")
        Spacer()
      }
    }.foregroundStyle(.white)
  }

  var body: some View {
    if #available(iOS 17.0, *) {
      content.containerBackground(for: .widget) { background }
    } else {
      content.padding().frame(maxWidth: .infinity, maxHeight: .infinity).background(background)
    }
  }
}

@main
struct PlaybackWidget: Widget {
  var body: some WidgetConfiguration {
    StaticConfiguration(kind: "TimbrePlayback", provider: ControlsProvider()) { _ in ControlsView() }
      .configurationDisplayName("提莫听书")
      .description("继续收听上次播放的书，或切换到上一集、下一集。")
      .supportedFamilies([.systemMedium])
  }
}
