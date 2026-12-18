# QuickJS 沙箱 API 速查

脚本运行在设备内的 QuickJS 中。不要依赖浏览器 DOM、`fetch`、Node 模块或定时器。下表列出源脚本可直接使用的函数。加密参数、HTML 选择器和登录示例见[开发指南](extension-dev-guide.md)。合规与隐私要求见[LEGAL_AND_PRIVACY.md](LEGAL_AND_PRIVACY.md)。

## 网络与页面

```js
const res = await http.get('https://example.com/books', {
  params: { q: params.keyword, page: params.page }, timeoutMs: 10000
})
if (res.status < 200 || res.status >= 300) throw new Error('搜索 HTTP ' + res.status)
const data = JSON.parse(res.body)
```

`http.get(url, options)` 与 `http.post(url, options)` 返回 `{status, headers, body}`，响应正文为文本，头名称小写。`params` 编码进查询串，`headers` 传请求头。POST 按服务要求选择 `json`、`form` 或 `body` 之一。单次响应上限 10 MiB，默认请求超时 30000 毫秒。音频内容交给播放器拉取。

| 全局函数 | 用途 |
| --- | --- |
| `registerSource(source)` | 注册主源，见[字段契约](source-contract.md) |
| `htmlSelect(html, {list, fields, base})` | 按 CSS 选择器取字段，相对链接依赖 `base` |
| `htmlText(html)` | 将 HTML 转为文本 |
| `await sleep(ms)` | 请求间隔，0–5000 毫秒 |
| `timestamp()`、`timestampMs()` | 秒、毫秒时间戳 |
| `log(...args)` | 输出调试信息，避免记录账号和授权信息 |
| ~~`cookies(url)`~~ | **已废弃**：原文暴露登录 Cookie 给源脚本有账号安全风险，新源禁止使用，见下文宿主托管鉴权 |
| `getPref(key, defaultValue)`、`setPref(key, value)` | 同步读写字符串设置。空值读取时回退到默认值 |

## 编码和计算

| 类别 | 函数 |
| --- | --- |
| URL | `urlEncode(text)`、`urlDecode(text)` |
| 字节转换 | `utf8ToBytes`、`bytesToUtf8`、`hexToBytes`、`bytesToHex` |
| Base64 | `base64Encode`、`base64Decode`、`base64ToUtf8` |
| 随机字节 | `randomBytes(n)` |
| 摘要 | `md5Hex(text)`、`sha256Hex(text)`、`hmacSha256Hex(key, text)` |
| AES | `aesEcbEncryptB64(data, key)`、`aesEcbDecrypt(data, key)`、`aesCbcEncrypt(data, key, iv)`、`aesCbcDecrypt(data, key, iv)` |
| 认证加密 | `aesGcmEncrypt`、`aesGcmDecrypt`、`chacha20Poly1305Encrypt`、`chacha20Poly1305Decrypt`。参数顺序为 `key, nonce, data`，解密输入包含认证标签 |
| 其他 | `sm4EcbEncrypt(data, key)`、`sm4EcbDecrypt(data, key)`、`rsaEncrypt(data, modulusHex, exponentHex)` |

离线 Node 测试只提供注册、模拟 HTTP、时间戳、URL 编解码、空日志和无等待的 `sleep`。调用其他桥接函数的源需在目标 App 验证。HTTP 模拟按方法和 URL 匹配，不区分 POST 正文。


## 登录态：宿主托管鉴权（替代 cookies(url)）

`cookies(url)` 把登录 Cookie 原文交给源脚本，脚本可解析账号标识、拼接请求头甚至外传，存在账号被盗风险，已标记废弃。

替代写法：源脚本在 manifest 中声明需要登录与访问域名，用户在宿主内完成登录后，宿主对同域 `http.get/post` 自动注入登录态；脚本只发普通请求，永远看不到 Cookie 原文。

```js
// 新写法：什么都不用拼，宿主自动注入同域登录态
const res = await http.get('https://api.example.com/v1/me')
```

老源迁移对照：

| 老写法 | 新写法 |
| --- | --- |
| `cookies(url)` 读原文后解析账号标识 | 删除；需要用户信息时调服务方授权的用户信息接口 |
| 手动拼 `Cookie` 请求头 | 删除；宿主同域自动注入 |
| 判断是否登录看 Cookie 是否含某字段 | 调授权接口，按返回状态判断（如 401 视为未登录） |
| 把令牌存 `setPref` 续期 | 优先宿主托管；确需自存时只存服务方发放的令牌且不得外传 |
