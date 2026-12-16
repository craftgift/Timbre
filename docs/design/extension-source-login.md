# 扩展源登录能力移植方案（设计稿 v1，P0–P2 已实施）

> **实施状态（2026-12-13）**：P0 / P1 / P2 已落地并通过单元测试与真机验证，P3（`render` / `sniff`）未做。
> 与本文的偏差与遗留见文末「13. 实施回填」，改动以代码为准。
>
> 目标：让 `.jdr` 扩展源具备「用户用自己的账号登录 → 后续请求自动带 Cookie → 会员/已购内容可播」的能力，
> 对齐 ShunSources 5.7 插件的 `loginUrl` / `checkLogin` / `host.cookies()` / `getPref` 契约。
>
> 硬约束：**不改变现有 jdr 源、播放链路、网盘登录、扩展安装逻辑的行为**；能复用的复用；新增能力全部走可选参数与可选字段。

---

## 1. 非目标

以下明确不在本次范围：

- 不做账号密码托管：宿主永不接触用户密码，登录只发生在 WebView 里（与 ShunSources 一致）。
- 不做服务端：所有 Cookie 只存本机。
- 不改 `.jdr` 包格式（manifest 保持兼容，新增能力靠脚本内 `registerSource` 声明）。
- 不做 `render` / `sniff`（Cloudflare 人机验证、播放页嗅探）——列为 P3 可选项。
- 不改播放器、`MediaItemProvider`、`OnlineStreamingDataSource`：音频请求头链路已经通了。

---

## 2. 现状盘点（可复用资产）

| 资产 | 位置 | 复用方式 |
|---|---|---|
| 源脚本执行 | `core/extension-engine/.../JsSourceEngine.kt` | 在 `defineBindings` 追加可选 binding |
| HTTP 桥 | `core/extension-engine/.../SandboxHttp.kt:48` | 构造参数加可选 CookieJar |
| 音频请求头透传 | `SourceContract.kt:35` → `ResolvedStream.headers` → `OnlineStreamingDataSource.kt:279` | **已通，不改** |
| 引擎创建唯一入口 | `core/extension/.../ExtensionEngineProvider.kt:101-108` | 唯一必改点 |
| DataStore 工厂 | `core/extension/.../ExtensionStore.kt:70` | 照抄模式新建 store |
| WebView 登录页 | `features/cloudDrive/.../CloudDriveLoginScreen.kt:70-92` | 抽成通用登录页 |
| 域名白名单 | `CloudDriveWebSession.kt:8-13` | 逻辑照搬到源登录 |
| Cookie 导出/清除 | `CloudDriveWebSession.kt:15-35` | 同上 |
| 插件页 UI | `features/extensions/.../ExtensionsScreen.kt:347` | 源行加入口 |
| 导航注册 | `Destination.kt:169-179` + `ExtensionsScreen.kt:70` | 加一个 Destination |

结论：**地基齐了，缺的是「共享 Cookie 层」和「登录 UI 的通用化」**。

---

## 3. 分层设计

```
┌──────────────────────────────────────────────────────────────┐
│ features/extensions                                          │
│   ExtensionLoginScreen ── WebView ──┐                        │
│   ExtensionsScreen（源行：登录/已登录 昵称）│                   │
├──────────────────────────────────────┼───────────────────────┤
│ core/extension  (Android)            │                       │
│   ExtensionAuthService ──────────────┤ 登录编排               │
│     · invoke("login") → checkLogin   │                       │
│     · WebView cookie → jar 单向导入   │                       │
│   ExtensionCookieStore (DataStore)   │                       │
│   ExtensionPrefsStore  (DataStore)   │                       │
│   ExtensionAuthState   (Flow)        │                       │
├──────────────────────────────────────┼───────────────────────┤
│ core/extension-engine  (纯 JVM，无 Android)                   │
│   SourceCookieJar（接口）◄────────────┘ 由 Android 层实现注入  │
│   OkHttpSandboxHttp(jar?)   ← 请求前注入 / 响应后写回          │
│   JsSourceEngine(hostHooks?)  ← __cookies / __getPref ...     │
│   prelude.js  ← cookies() / getPref() / setPref()             │
└──────────────────────────────────────────────────────────────┘
```

关键点：`core:extension-engine` 是 `kotlin.jvm` 模块（见其 `build.gradle.kts`），**不能出现 WebView**。
所以纯 JVM 侧只定义接口与 hook，Android 实现全部落在 `core:extension` 与 `features/extensions`。

---

## 4. P0：共享 Cookie 层（零行为变化）

### 4.1 新增 `core/extension-engine/.../SourceCookieJar.kt`

```kotlin
public interface SourceCookieJar {
  /** 返回该 url 的 Cookie 头值："a=1; b=2"；无则空串。 */
  public suspend fun get(url: String): String
  /** 把响应的 Set-Cookie 原始值写入 jar。 */
  public suspend fun store(url: String, setCookies: List<String>)
  public suspend fun clear()
}
```

### 4.2 修改 `SandboxHttp.kt`

```kotlin
public class OkHttpSandboxHttp(
  baseClient: OkHttpClient,
  private val jar: SourceCookieJar? = null,   // ← 唯一签名变化，默认 null
) : SandboxHttp
```

- 请求前：`jar?.get(url)` 非空且插件未显式传 `Cookie` 头时，注入 `Cookie`。
  **插件显式传的 Cookie 优先**，保证现有源（自己拼 Cookie）行为不变。
- 响应后：`jar?.store(url, setCookies)`。
- `jar == null` 时整条分支短路 → 与当前代码逐字节等价。

这是「不影响原有功能」的第一道保证，P0 可独立合并、独立发布。

### 4.3 测试

`SandboxHttpCookieTest`（复用现有 `mockwebserver` 依赖）：
1. jar 为 null → 请求不带 Cookie（回归红线）
2. jar 有值 → 带 Cookie
3. 响应 Set-Cookie → jar 被写入
4. 插件显式 Cookie 头不被 jar 覆盖

---

## 5. P1：JS 宿主 API

### 5.1 `JsSourceEngine.create` 增参

```kotlin
public class SourceHostHooks(
  val cookies: (suspend (url: String) -> String)? = null,
  val getPref: (suspend (key: String) -> String?)? = null,
  val setPref: (suspend (key: String, value: String?) -> Unit)? = null,
)
```

`defineBindings` 里**仅在非 null 时**注册 `__cookies` / `__getPref` / `__setPref`。
不注册 → prelude 的降级分支生效 → 老宿主行为不变。

### 5.2 `prelude.js` 新增（带降级）

```js
globalThis.cookies = (url) =>
  typeof globalThis.__cookies === 'function' ? String(globalThis.__cookies(String(url))) : '';
globalThis.getPref = (key, def) => {
  if (typeof globalThis.__getPref !== 'function') return def;
  const v = globalThis.__getPref(String(key));
  return (v === undefined || v === null || v === '') ? def : String(v);
};
globalThis.setPref = (key, value) => {
  if (typeof globalThis.__setPref === 'function') globalThis.__setPref(String(key), value == null ? null : String(value));
};
```

ShunSources 的插件本身就写成 `typeof host.cookies === 'function'`（见 `ximalaya.js:25`），
所以**同一份插件脚本在加与不加 hook 的宿主上都能跑**，这是第二道保证。

### 5.3 登录契约（不动 jdr 格式）

`registerSource` 可选字段：`loginUrl`、`loginDesktop`、`loginAltUrl`、`checkLogin()`。

- `__sourceInfo` 追加两个布尔：`login: !!registered.loginUrl`、`canCheckLogin: typeof registered.checkLogin === 'function'`。
  现有解析只读 `obj["id"]`（`JsSourceEngine.kt:135-138`），新增字段不破坏任何调用方。
- 新增 stage：`__invoke("login", "")` → 调 `registered.checkLogin()`，返回字符串（昵称）或 `true`；
  抛错即「未登录」。`SourceContract` 不需要新解析器（登录结果单独一个轻量解析）。

### 5.4 移植 ShunSources 脚本时的 API 差异（必须处理）

他们的宿主 API 比本项目 prelude 宽，直接搬脚本会失败。逐项对应：

| ShunSources 写法 | 本项目现状 | 处理 |
|---|---|---|
| `host.aesEcbDecrypt(url, 'aaad3e4f...')`（**hex 密钥**，见 `ximalaya.js:209`） | `aesEcbDecrypt(data, key)` 走 `keyToB64`，把 key 当 **UTF-8 文本**再 base64 | 脚本改 `aesEcbDecrypt(url, hexToBytes(KEY))`；或宿主加 `__aesEcbDecryptHexB64` |
| `host.getJson(url, opts)` 直接返回对象 | `http.get()` 返回 `{status, headers, body}` 字符串 | 在 `common.js` 里包一层 `getJson`（10 行） |
| `host.getString / getHtml / parseHtml` | `http.get` 有，**无 HTML 解析器** | 见 5.5 |
| `host.sniff / render` | 无 | P3 |
| `host.toast / progress / sleep` | 无 | 可选，`sleep` 用 Promise 即可 |
| `host.userAgent / webViewUA` | 无 | P3 与 render 一起 |

**`aesEcbDecrypt` 那条是最容易踩的坑**：直接搬喜马拉雅脚本会解密失败且报「播放地址解密失败」，看起来像网站改版，实际是密钥编码不同。

### 5.5 可移植范围（按源的取数方式划分）

- **JSON 接口类 —— 可直接移植**：喜马拉雅、网易云（播客/音乐）、蜻蜓FM、哔哩哔哩、懒人听书（免费章节）、听友听书。
  这批只需要 `cookies` / `getPref` / `setPref` 三个 hook。
- **HTML 解析类 —— 需要先补 `parseHtml`**：`sites.js`（PTCMS 系列）、`cms.js`、`zblog.js`。
  它们依赖 cheerio 风格的 `doc.select(sel)` / `.text()` / `.absUrl()`，宿主没有就完全跑不起来。
  补一个轻量解析器（jsoup 桥 + JS 侧包装）约 2–3 天，建议放 P3。
- **视频/直播类**（抖音、B站直播）：还依赖 `sniff` 与签名逻辑，属最重的一档。

结论：**P0–P2 的目标应锁定「JSON 接口类源可登录可播」，不要承诺复刻整个插件包。**

---

## 6. P2：Android 侧实现

### 6.1 新增文件（全部在 `core/extension`，不碰 engine）

| 文件 | 职责 |
|---|---|
| `ExtensionCookieStore.kt` | 实现 `SourceCookieJar`；OkHttp `Cookie` 解析 + DataStore 持久化；**按 sourceId 分区** |
| `ExtensionPrefsStore.kt` | sourceId → `Map<String,String>`；供 `getPref/setPref` |
| `ExtensionAuthState.kt` | `sourceId → {nickname, loggedInAtMillis}` 的 Flow，供 UI |
| `ExtensionAuthService.kt` | 登录编排：导出 WebView Cookie → 写 jar → `invoke("login")` → 落 AuthState |

DataStore 复用 `ExtensionStoreFactory.create(...)` 的模式（`ExtensionStore.kt:70-83`），
文件名分别为 `extensionCookies` / `extensionPrefs` / `extensionAuth`。

### 6.2 登录时序

```
插件页点「登录」
  → useEngine(sourceId) { __sourceInfo } → 拿 loginUrl / loginDesktop
  → 打开 ExtensionLoginScreen（WebView + CookieManager）
  → 用户在真实站点完成登录（密码/扫码，宿主全程不接触）
  → onPageFinished → CookieManager.getInstance().flush()
  → 导出 CookieManager.getCookie(loginOrigin) → 写入该源 CookieStore
  → useEngine { invoke("login") } → 插件里的 checkLogin() 用带 Cookie 的请求验证
  → 成功：AuthState 写昵称 → UI 显示「已登录 张三」
  → 之后 search / chapters / audio 的所有请求自动带 Cookie
```

### 6.3 三处关键取舍

**① Cookie 同步只做单向（WebView → jar），不做双向桥。**
登录瞬间导一次即可。之后 Cookie 轮换由 `OkHttpSandboxHttp` 在每次响应的 `Set-Cookie` 上自动维护，
不需要回流 WebView。双向桥（`CookieManager` ↔ `CookieJar`）复杂度高、收益为零。

**② 按 sourceId 隔离，且加域名白名单。**
`ExtensionCookieStore.get(url)` 内部先校验 `url.host` 属于该源的允许域（登录 URL 的 eTLD+1 及其子域），
否则返回空。防止 A 源读到 B 源的凭据。`CloudDriveWebSession.kt:11-12` 的
`https + userInfo == null + 端口 443 + 域名后缀匹配` 直接照搬。

**③ 退出登录复用网盘的清除写法。**
`CloudDriveWebSession.kt:20-35` 的「逐个 cookie 名写 Max-Age=0，连同 Domain 变体」逻辑抽成
`fun CookieManager.clearOrigin(origin, domains)`，网盘与源登录共用（这属于**纯抽取，不改网盘行为**）。

### 6.4 `features/extensions` 改动

| 位置 | 改动 |
|---|---|
| `ExtensionsScreen.kt:347` 的 `SourceRow` | 尾部加一个「登录 / 已登录 昵称」按钮，点击进登录页 |
| `ExtensionsViewModel` | 注入 `ExtensionAuthService`，暴露 `authState` Flow；加 `onLoginClick` / `onLogout` |
| 新 `ExtensionLoginScreen.kt` | WebView 登录页，复用 `CloudDriveLoginWebViewClient` 的思路（loading/blocked/failed 三态） |
| `Destination.kt` | 新增 `data class ExtensionLogin(val sourceId: String, val origin: Origin)` |
| `ExtensionsScreen.kt:70` | 注册新 NavEntryProvider |

按钮显示条件：该源 manifest 声明了 `login` 能力，或 AuthState 已有记录。
（manifest 的 `capabilities` 加 `login` 是可选加速项；不加也能靠 `__sourceInfo` 探测。）

---

## 7. `core/extension` 唯一必改点

`ExtensionEngineProvider.kt:101-108`：

```kotlin
return JsSourceEngine.create(
  sourceId = sourceId,
  script = script,
  scriptName = meta.script,
  http = OkHttpSandboxHttp(client, cookieStore.forSource(sourceId)),  // ← 新增
  log = { ... },
  additionalScripts = recommenderScripts,
  hostHooks = SourceHostHooks(                                        // ← 新增
    cookies = { url -> cookieStore.forSource(sourceId).get(url) },
    getPref = { key -> prefsStore.get(sourceId, key) },
    setPref = { key, value -> prefsStore.set(sourceId, key, value) },
  ),
)
```

其余 290 行不动。`CachedEngine` 缓存键是 `installedAtMillis`，Cookie 在独立 store 中，
包升级不会清登录态（符合预期）。

---

## 8. 分期与验收

| 阶段 | 内容 | 工期 | 验收 |
|---|---|---|---|
| P0 | `SourceCookieJar` + `OkHttpSandboxHttp(jar?)` + 单测 | 0.5–1 天 | 4 个单测通过；`SampleSourcesTest` 原样通过 |
| P1 | hostHooks + prelude 三个函数 + `__sourceInfo.login` + `__invoke("login")` | 1 天 | 老脚本（`itingshu.js` / `tingyoufm.js`）行为不变 |
| P2 | CookieStore / PrefsStore / AuthState / AuthService / 登录页 / 插件页入口 / 退出 | 2–3 天 | 真机登录喜马拉雅 → checkLogin 返回昵称 → 会员章节可播 |
| P3（可选） | `render` / `sniff`（人机验证、播放页嗅探） | 2 天 | 懒人付费章节、Cloudflare 站点 |

P0–P2 合计约 **4–5 天**，可三批独立合并，任一批不通过都不阻塞前一批。

---

## 9. 测试计划

**单测（必须）**
- `SandboxHttpCookieTest`：null jar 不带 Cookie / 有 jar 带 / Set-Cookie 写回 / 显式头优先
- `SourceCookieJarIsolationTest`：A 源写不进 B 源；跨域读取返回空
- `JsSourceEngineLoginInfoTest`：老脚本 `__sourceInfo.login == false`；新脚本为 true
- `ExtensionPrefsStoreTest`：持久化往返、`null` 删除
- 回归红线：`core/extension-engine` 现有的 `SampleSourcesTest`、`SandboxHttpWireRegressionTest` 必须零改动通过

**UI（Molecule + Turbine，按项目既有写法）**
- `AuthState` → `ExtensionsViewState`：未登录 / 登录中 / 已登录昵称 / 登录失败四种态

**真机（人工）**
- 喜马拉雅（Cookie 探针）、蜻蜓（token 续期，需 `getPref/setPref`）、网易云（301 判定）
- 弱网：登录页超时、checkLogin 超时、checkLogin 抛错后的重试

---

## 10. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| WebView Cookie 与 OkHttp 不同源 | 登录成功但请求 401 | 登录完成必须显式 `flush()` + 导出写入 jar；这是唯一同步点，要好测试 |
| `useEngine` 的 per-source Mutex | 登录校验与播放 audio() 串行，可能卡顿 | 登录页打开时播放一般已暂停；UI 上登录中禁用该源的播放入口 |
| QuickJS 内存上限 | checkLogin 解析大 JSON 抛错 | 复用现有 `memoryLimitBytes`；checkLogin 只返回昵称，不做大解析 |
| 站点改版 / 风控收紧 | 登录态失效 | 明确「失效时提示重新登录」，不做自动重登（refresh_token 这类逻辑交给插件自己用 prefs 实现，如蜻蜓） |
| 凭据落盘 | 隐私 | filesDir 私有 + 按源隔离；P3 可用 Android Keystore 包装 DataStore 文件 |
| 合规 | 商店审核 / 站点条款 | 功能定位为「用户登录自己的账号」；`PRIVACY.md` 补一条：账号会话仅存本机、不经过我方服务器 |

---

## 11. 明确不动的清单

- `JdrArchive` / manifest 格式 / `ExtensionManager` 的安装与回滚
- `SourceContract` 的三个 stage 解析
- 播放器、`MediaItemProvider`、`OnlineStreamingDataSource`、`OnlineChapterDownloader`
- `features/cloudDrive` 的现有行为（只抽取工具方法，不改调用）
- 现有 `.jdr` 源脚本（samples 两份）

---

## 12. 需要拍板的两个点

1. **登录按钮的显示依据**：manifest `capabilities` 加 `login`（UI 无需加载引擎即可显示，需插件作者配合），
   还是纯运行时 `__sourceInfo` 探测（零格式改动，但列表要惰性加载引擎）。**建议：manifest 声明为主、探测兜底。**
2. **是否要 P3 的 `sniff`**：不做的话，「付费章节走播放页嗅探」这一类源（懒人听书模式）登录后仍拿不到地址。

---

## 13. 实施回填（2026-12-13）

### 13.1 落地文件

| 层 | 文件 | 说明 |
|---|---|---|
| engine | `SourceCookieJar.kt`（新） | `get/store/clear`，同步接口 |
| engine | `SourceHostHooks.kt`（新） | `cookies/getPref/setPref` 全 nullable + `SourceProfile`（含 `loginAltUrl`） |
| engine | `SandboxHttp.kt` | 请求前注 Cookie（脚本显式头优先）、响应后写回；**写回失败不再拖垮请求** |
| engine | `JsSourceEngine.kt` | `create(hostHooks)`；`__sourceInfo` 解析 `loginUrl/loginDesktop/loginAltUrl/canCheckLogin`；`unb64` 兼容 URL-safe |
| engine | `prelude.js` | 三个 hook 带 `typeof` 降级；`__invoke("login")` → `checkLogin()` |
| android | `ExtensionSessionStore.kt`（新） | Cookie/Pref/账号同存，内存镜像 + 150ms 防抖；**Set-Cookie 自解析，绕开 okhttp 的 public-suffix 资源** |
| android | `ExtensionAuthService.kt`（新） | profile / completeLogin / logout |
| android | `ExtensionEngineProvider.kt` | 每源一个 jar + hooks（唯一必改点） |
| ui | `ExtensionLoginScreen.kt` / `ExtensionLoginViewModel.kt`（新） | 通用 WebView 登录页（登录 URL / 桌面版页面切换，不针对具体站点注入脚本） |
| ui | `ExtensionsScreen.kt` / `ExtensionsViewModel.kt` | 源行「登录 / 已登录 昵称」；**仅 `capabilities` 含 `login` 或已有会话时显示** |
| nav | `Destination.kt` | `ExtensionLogin(sourceId, origin)` |

### 13.2 与本文的偏差

1. **Store 合并**：方案要三个文件（`CookieStore` / `PrefsStore` / `AuthState`），实际合并为 `ExtensionSessionStore` 一个 DataStore 文件 —— 三者原本同生命周期，拆开只会多三次写入。
2. **域名白名单未做**：隔离靠 `sourceId` 分桶实现，同源内未再校验「允许域」（风险低：该源的 cookie 本来就由它自己的登录产生）。
3. **退出登录未抽取网盘 `clearOrigin`**：`ExtensionAuthService` 自带一份 `Max-Age=0` 写法，与网盘重复约 10 行。
4. **登录页未复用 `CloudDriveLoginWebViewClient`**：独立实现，代价是后续单独踩了视口 / UA / 导流浮层的坑（已修，见下）。
5. **`loginAltUrl` 已补**（本次回填时实现）：登录页顶部出现「电脑版 / 手机版」切换，UA 随之切换，WebView 按 URL 为 key 重建。

### 13.3 实施中发现的上游缺陷（已修）

- **Cookie 域过窄**：登录在 `m.ximalaya.com`、校验在 `www.ximalaya.com`，按登录 host 存 cookie 会让校验永远 401。改为按可注册域存。
- **`HttpUrl.topPrivateDomain()` 不可用**：工程未打包 okhttp 的后缀资源，Android 上直接抛 `Unable to load PublicSuffixDatabase.list resource`。改为自实现 `registrableDomain()`。
- **`okhttp3.Cookie.parse` 同样依赖该资源**：任何带 `Domain` 属性的 `Set-Cookie` 都会抛异常，且原代码无保护 —— 会让整个请求失败。改为自写 `Set-Cookie` 解析 + 写入侧 try/catch。
- **URL-safe base64**：喜马拉雅播放地址含 `-`/`_`，`unb64` 只认标准字母表，报 `Illegal base64 character 5f`。已兼容两种字母表并补 padding。

### 13.4 未完成 / 已知限制

- **P3 未做**：`render` / `sniff` 缺失，「付费章节走播放页嗅探」类源仍拿不到地址。
- ~~导入源包后引擎未可靠重建~~ **已修复**：`useEngine` 现按「脚本文件 size+mtime 指纹（`scriptStamp`）+ `installedAtMillis`」双键比对缓存，包文件一变引擎必然重建（`ExtensionEngineProvider.kt`）。
- **章节付费标记走标题前缀**（源侧方案）：源包升级后，已打开过的书章节不刷新，需手动清一次。要根治得让章节随 `installedAtMillis` 失效，或改为宿主可空字段 + 徽标。
- **测试缺口**：UI 四态（未登录/登录中/已登录/失败）、弱网与超时重试未覆盖；`ExtensionSessionStore` 已补 6 项 Robolectric 测试。

### 13.5 第 12 节的拍板结果

1. 登录按钮：**manifest `login` 能力为准**（`capabilities` 含 `login` 或已有会话才显示），不做惰性加载引擎探测。
2. `sniff`：暂不做，登记在上面的「未完成」里。
