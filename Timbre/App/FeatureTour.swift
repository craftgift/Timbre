import SwiftUI

struct FeatureTour: View {
  let done: () -> Void
  @State private var page = 0
  private let pages = [
    ("music.note.list", "跟着歌词听", "导入支持音乐的接口源。播放时左滑封面看歌词，轻点某一行就能从那里听起。"),
    ("folder.badge.plus", "把喜欢的单集留下来", "轻点播放器顶部的文件夹收藏音频，长按可以改存到本机或 WebDAV。旁边的播放模式会按书记住。"),
    ("dot.radiowaves.left.and.right", "把播客放上书架", "打开书架右上角的文件夹，搜索节目或导入 RSS、Atom 和 OPML。订阅后，到节目详情里选择加入书架。")
  ]
  var body: some View {
    VStack {
      HStack {
        Text("提莫听书  ·  iOS 5.2").font(.subheadline.bold()).foregroundStyle(.secondary)
        Spacer()
        Button("跳过", action: done)
      }.padding()
      TabView(selection: $page) {
        ForEach(pages.indices, id: \.self) { i in
          VStack(spacing: 24) {
            Image(systemName: pages[i].0).font(.system(size: 64)).foregroundColor(AppColor.primary)
              .frame(width: 152, height: 152).background(AppColor.primary.opacity(0.1), in: Circle())
            Text(pages[i].1).font(.title2.bold())
            Text(pages[i].2).foregroundStyle(.secondary).lineSpacing(6).multilineTextAlignment(.center)
          }.padding(32).tag(i)
        }
      }.tabViewStyle(.page(indexDisplayMode: .never))
      HStack {
        ForEach(pages.indices, id: \.self) { i in
          Capsule().fill(AppColor.primary.opacity(i == page ? 1 : 0.2)).frame(width: i == page ? 24 : 8, height: 7)
        }
      }.padding()
      Button {
        if page == 2 { done() }
        else { withAnimation { page += 1 } }
      } label: {
        Text(page == 2 ? "打开书架" : "下一页").frame(maxWidth: .infinity).padding(8)
      }.buttonStyle(.borderedProminent).padding(24)
    }
  }
}
