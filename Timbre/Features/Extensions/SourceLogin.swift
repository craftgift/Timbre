import SwiftUI
import WebKit

struct SourceLoginButton: View {
  let ext: InstalledExtension
  let meta: ExtensionSourceMeta
  let store: ExtensionStore
  @State private var showing = false
  @State private var status = ""
  @State private var program: SourceProgram?

  var body: some View {
    Button(status.isEmpty ? sourceText("登录", "Sign in") : status) {
      let source = InstalledSource(extensionId: ext.id, extensionName: ext.name,
                                   allowInsecure: ext.allowInsecure, meta: meta)
      program = store.scriptText(for: source)
      showing = true
    }
    .lineLimit(1).frame(maxWidth: 96).buttonStyle(.borderless)
    .onAppear {
      if status.isEmpty, KeychainStore.get(account: SourceSession.key(package: ext.id, source: meta.id)) != nil {
        status = sourceText("登录管理", "Account")
      }
    }
    .sheet(isPresented: $showing) {
      if let program { LoginPage(program: program, status: $status) }
      else { Text(sourceText("无法读取登录脚本，请重新导入接口源", "Unable to load the sign-in script. Reimport the source.")) }
    }
  }
}

private struct LoginPage: View {
  let program: SourceProgram
  @Binding var status: String
  @Environment(\.dismiss) private var dismiss
  @State private var store = WKWebsiteDataStore.nonPersistent()
  @State private var mobile: URL?
  @State private var alternate: URL?
  @State private var desktop = false
  @State private var host = ""
  @State private var problem = ""
  @State private var checking = false
  private var active: URL? { desktop ? alternate ?? mobile : mobile }

  var body: some View {
    NavigationStack {
      VStack(spacing: 10) {
        Text(host).font(.caption.monospaced()).lineLimit(2)
        if !problem.isEmpty { Text(problem).foregroundStyle(.red).font(.footnote) }
        if let active {
          LoginBrowser(url: active, desktop: desktop, store: store, host: $host)
            .id(active.absoluteString + String(desktop))
          HStack {
            Button(desktop ? sourceText("手机版", "Mobile") : sourceText("电脑版", "Desktop")) { desktop.toggle() }
            Spacer()
            Button(sourceText("退出登录", "Sign out"), role: .destructive) {
              SourceSession.clear(package: program.package, source: program.meta.id)
              status = ""
              dismiss()
            }
            Spacer()
            Button(checking ? sourceText("正在确认", "Checking…") : sourceText("完成登录", "Done")) { verify(active) }.buttonStyle(.borderedProminent)
          }.disabled(checking).padding(.horizontal)
        } else if problem.isEmpty { ProgressView() }
        Spacer(minLength: 0)
      }
      .navigationTitle(program.meta.name).navigationBarTitleDisplayMode(.inline)
      .toolbar { ToolbarItem(placement: .cancellationAction) { Button(sourceText("关闭", "Close")) { dismiss() }.disabled(checking) } }
      .interactiveDismissDisabled(checking)
      .task {
        do {
          let json = try await ExtensionSourceService.shared.run(
            script: program, allowInsecure: false, stage: "__loginInfo", params: [:])
          let config = try SourceContract.anyObject(json) as? [String: Any]
          func link(_ key: String) -> URL? {
            guard let raw = config?[key] as? String, let url = URL(string: raw),
                  url.scheme == "https", url.host != nil, url.user == nil, url.password == nil else { return nil }
            return url
          }
          mobile = link("url")
          alternate = link("alternate")
          desktop = config?["desktop"] as? Bool ?? false
          if mobile == nil { problem = sourceText("接口源没有提供有效的 HTTPS 登录地址", "This source did not provide a valid HTTPS sign-in URL.") }
        } catch { problem = error.localizedDescription }
      }
    }
  }

  private func verify(_ url: URL) {
    checking = true
    problem = ""
    Task { @MainActor in
      defer { checking = false }
      let previous = KeychainStore.get(account: program.account)
      do {
        let cookies = await store.httpCookieStore.allCookies()
        try SourceSession.store(cookies, login: url, program: program)
        let answer = try await ExtensionSourceService.shared.run(
          script: program, allowInsecure: false, stage: "checkLogin", params: [:])
        let value = try SourceContract.anyObject(answer)
        if let name = value as? String, !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
          status = String(name.prefix(12))
        } else if (value as? Bool) == true {
          status = sourceText("已登录", "Signed in")
        } else { throw SourceEngineError.source(sourceText("尚未完成登录", "Sign-in incomplete")) }
        dismiss()
      } catch {
        if let previous { KeychainStore.set(previous, account: program.account) }
        else { KeychainStore.remove(account: program.account) }
        problem = sourceText("登录未通过验证，请检查账号或重试", "Sign-in could not be verified. Check your account or try again.")
      }
    }
  }
}

private struct LoginBrowser: UIViewRepresentable {
  let url: URL
  let desktop: Bool
  let store: WKWebsiteDataStore
  @Binding var host: String

  final class Coordinator: NSObject, WKNavigationDelegate {
    var host: Binding<String>
    init(_ host: Binding<String>) { self.host = host }

    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
      guard let url = navigationAction.request.url, url.scheme == "https" else {
        decisionHandler(.cancel)
        return
      }
      if navigationAction.targetFrame?.isMainFrame == true { host.wrappedValue = url.host ?? "" }
      decisionHandler(.allow)
    }
  }
  func makeCoordinator() -> Coordinator { Coordinator($host) }
  func makeUIView(context: Context) -> WKWebView {
    let config = WKWebViewConfiguration()
    config.websiteDataStore = store
    config.defaultWebpagePreferences.preferredContentMode = desktop ? .desktop : .mobile
    let view = WKWebView(frame: .zero, configuration: config)
    view.navigationDelegate = context.coordinator
    view.load(URLRequest(url: url))
    return view
  }
  func updateUIView(_ view: WKWebView, context: Context) {}
}
