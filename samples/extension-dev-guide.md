# 接口源开发指南

本文讲解如何把一个"搜索 / 章节 / 音频"三段式接口改写成 Timbre 的 JS 接口源，打包成  
`.jdr` 并导入播放器。文中用三个**脱敏/真实示例**演示常见技术形态：

- **示例源 A**：MD5 时间戳 token + AES-ECB 签名请求（最常见的签名类接口）
- **示例源 B**：guest 授权 + AES-GCM/XChaCha 加密载荷 + 纯算法设备指纹（加密类接口）
- **示例源 C**：B站有声（Cookie 风控预热 + Wbi 签名 + 防盗链 Referer 头）——  
  **完整可运行的源**在 [abts-bili/](abts-bili/) 目录，遇到 Web API 类站点直接抄它

从[空白模板](_template.js)或[最小示例包](demo-source/)开始，使用前请替换示例地址。需要离线测试分页时可用[通用分页示例](paged-source/)。

---

## 一、契约对照：Python `parse(params)` ↔ JS `registerSource`

| Python 版（三段式脚本引擎）                            | Timbre JS 版                                         |
| -------------------------------------------- | --------------------------------------------------- |
| 每个阶段一个 `def parse(params):`                  | 一个脚本里写三个 `async` 函数：`search / chapters / audio`     |
| `params.get('keyword')`                      | `params.keyword`（`params` 是对象）                      |
| `requests.get(url, params=..., headers=...)` | `await http.get(url, {params, headers, timeoutMs})` |
| `requests.post(url, data=..., json=...)`     | `await http.post(url, {body, json, headers})`       |
| `return [{'id':..,'bookTitle':..}, ...]`     | `return [{id:.., bookTitle:..}, ...]`               |
| `print(...)` 调试                              | `log(...)`（Logcat 过滤 `jdr:` 可见）                     |
| 抛异常表示失败                                      | `throw new Error('原因')`                             |

**返回字段标准**：

| 阶段       | 必填                                    | 可选                                          | 透传的自定义字段               |
| -------- | ------------------------------------- | ------------------------------------------- | ---------------------- |
| search   | `id`、`bookTitle`                      | `bookImage`、`bookAnchor`、`bookDesc`、`count` | 缓存命中时传给 chapters |
| chapters | `chapter_id`、`title`                  | `order`、`duration`、`artist`、`cover` | 缓存命中时传给 audio 和 subtitles |
| audio    | 返回 `http(s)://...` 字符串（或 `{url:...}` 或 `{url:..., headers:{...}}`） | `headers`（拉流时要带的请求头，见下） |                        |
| subtitles（可选） | `start`、`text`                   | `end`（缺省时用下一条的 start 补齐，最后一条默认 4 秒） | —                      |

搜索结果用 `bookImage` 和 `bookAnchor` 表示整本书或歌单的封面与作者。每章可用 `artist` 指定演播者或歌手，用 `cover` 指定单曲封面。`duration` 单位为秒。以下条目既适用于完整数组，也适用于分页的 `items`。

```json
{"chapter_id":"song-42","title":"夏夜","artist":"小林","cover":"https://example.com/42.jpg","order":3,"duration":235}
```

建议使用表中的标准字段。宿主也识别以下别名。

- 搜索 `bookTitle` 可写 `title`，`bookAnchor` 可写 `author` 或 `teller`，`bookImage` 可写 `cover`，`bookDesc` 可写 `intro` 或 `description`，`count` 可写 `trackCount` 或 `total`。
- 章节 `chapter_id` 可写 `id` 或 `trackId`，`title` 可写 `name`，`order` 可写 `index` 或 `episode_num`，`duration` 可写 `durationSeconds`，`artist` 可写 `anchor`。
- 音频对象的 `url` 可写 `audio_url`、`playUrl` 或 `play_url`。

**audio 的三种返回形态**（按需选用，完全向后兼容）：

```js
return 'https://cdn.example.com/a.mp3';                          // ① 纯URL:无特殊头,与旧版行为一致
return { url: 'https://cdn.example.com/a.mp3' };                 // ② 对象:等价于①
return {                                                          // ③ 防盗链CDN:拉流要带请求头
  url: 'https://upos-sz-mirror08c.bilivideo.com/...m4s',
  headers: { Referer: 'https://www.bilibili.com/' },
};
```

形态③解决"CDN 防盗链"类站点（B站/部分网盘直链等）：这类CDN校验请求头（典型是  
`Referer`），播放器直接拉流会 403。脚本在 audio 里把头一起返回，播放器拉流时自动  
带上——**头只作用于该源该章的拉流请求，不会影响其他源**。头名/值会做 CRLF 注入过滤，  
非法头被静默丢弃。需要 UA/Cookie 的站点写法相同：`headers: { Referer: '...', 'User-Agent': '...', Cookie: '...' }`。

**透传与重启恢复**

- 宿主只合并顶层 JSON 基本值（字符串、数字、布尔值和 `null`），跳过对象和数组。宿主基础参数优先，分页时还会移除搜索结果中的 `cursor`。
- 搜索与章节的附加字段分别保存在进程内缓存中。章节缓存按最近使用顺序保留 200 条，长列表可能很快淘汰前面的记录，重启后缓存也会丢失。请用稳定的 `bookId` 和 `chapterId` 设计回退路径。若业务 ID 不同，应根据稳定 ID 重新查询映射。
- 调用 `audio` 时，若缓存的章节字段中没有 `order` 且宿主有正数集号，宿主会补上该值。不要假设 `order` 一定存在，`subtitles` 也没有此补值保证。

**下一阶段拿到的 params**：

- `search`：`{ keyword, page, limit }`
- `chapters`：`{ bookId, page, size, cursor?, ...search 自定义字段 }`
- `audio`：`{ bookId, chapterId, order?, ...chapters 自定义字段 }`
- `subtitles`：`{ bookId, chapterId, ...chapters 自定义字段 }`

---

## 二、示例源 A：MD5 token + AES-ECB 签名

这类接口的典型流程：请求带 `time` 秒级时间戳 + `md5(密钥前缀 + 时间戳)` 动态 token；  
音频接口要求把参数 JSON 用 AES-128-ECB 加密后 base64 放进 query。

### 1. 配置与请求头

```js
;(function () {
  var HOST = 'https://api.example-a.com';
  var TOKET = 'YOUR_TOKEN_PREFIX';
  var DEVICE_KEY = 'YOUR_16CHAR_KEY';          // AES-128 密钥（16 字节）
  var APP_VERSION = '2.6.5';
  var LIMIT = 30;

  function baseHeaders() {
    return {
      'User-Agent': 'Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36',
      Accept: 'application/json',
    };
  }
```

### 2. 搜索：动态 token

Python 原型：

```python
ts = int(time.time())
token = hashlib.md5(f"{TOKET}{ts}".encode()).hexdigest()
requests.get(f"{HOST}/search", params={'key': kw, 'time': ts, 'token': token, ...})
```

JS 对应：

```js
async search(params) {
  var ts = timestamp();                        // 秒级时间戳 = int(time.time())
  var resp = await http.get(HOST + '/search', {
    headers: baseHeaders(),
    params: { key: params.keyword, page: params.page, limit: LIMIT,
              time: ts, token: md5Hex(TOKET + ts), appVersion: APP_VERSION },
    timeoutMs: 15000,
  });
  if (resp.status !== 200) throw new Error('搜索失败: HTTP ' + resp.status);
  var data = JSON.parse(resp.body);            // requests 自动解 JSON，这里要手动
  var result = [];
  for (var i = 0; i < data.list.length; i++) {
    var item = data.list[i];
    result.push({
      id: String(item.id),
      bookTitle: item.name,
      bookImage: item.cover || '',
      bookAnchor: item.author || '',
      bookDesc: item.intro || '',
      count: item.tracks || 0,
    });
  }
  return result;
}
```

要点：`md5Hex(字符串)` 直接可用；`params` 里的 query 会自动 URL 编码（等价 requests）。

### 3. 章节

同构：请求书籍的章节列表，解析后返回 `chapter_id / title / order`，并把后续需要的  
自定义字段（如原始章节号）塞回去透传给 audio。

**分页模式**需要在对应源的 `capabilities` 中加入 `chapterPaging`。同级的 `chapterPagingOptions` 可配置 `pageSize`（整数 1–100，默认 30）和 `prefetchDistance`（整数 0–100，默认 5）。`1/0` 表示每批一首，播完或手动下一集时续取。

- 首批 `page=1`，不带 `cursor`。后续请求传回上一批的 `nextCursor`。返回对象 `{items, nextCursor, isStream}`，其中 `items` 必须是数组且长度不超过本次 `size`。
- `nextCursor` 用字符串，缺省、空白或 `null` 表示结束。请求失败应抛错以便重试。`isStream` 为布尔值，默认 `false`。无限推荐流可设为 `true`，其中的点播歌曲仍填写真实时长。
- 播放窗口最多保留 120 章，游标在进程重启后丢失。为便于从首批重建，有限列表应使用稳定 ID 和全局递增的 `order`。详见[通用章节分页](chapter-paging.md)与[分页模板](paged-source/)。

**完整列表模式**适用于未声明 `chapterPaging` 的源。宿主传 `page=1, size=0`，脚本一次返回完整数组，App 不会自动翻页。

- `params.size = 0` 表示"不限"，不要写成 `parseInt(params.size, 10) || 30` 把 0 当默认值；
- 源站是分页接口时，在脚本内部循环拉完所有页再返回。
- 分页接口有限流时，循环里用 `await sleep(...)` 降速、空页先重试再判定到底（写法见「三·十」）；
- 单页失败不要整本抛错：返回已拿到的章节，`log()` 出失败页码，让用户至少能听前面的；
- 同一 `chapter_id` 只返回一次，`order` 从 1 连续递增（缺号会让播放顺序错乱）。
- 直播章节（电台 / 电视直播）`duration` 填 `0`：App 会按直播处理——不显示进度条、
  不记录播放位置。填了时长反而会被当成点播，出现进度来回跳的假象。

### 4. 音频：AES-ECB 加密请求体

Python 原型：

```python
inner_md5 = hashlib.md5(f"{book_id}-{chapter_id}.mp3".encode()).hexdigest()
inner_sign = aes_ecb_b64(f"{APP_VERSION}-{ts}-{inner_md5}", DEVICE_KEY)
body = aes_ecb_b64(json.dumps({"bookID":..., "chapterID":...}, separators=(",",":")), DEVICE_KEY)
```

JS 对应：

```js
var ts = timestamp();
var innerMd5 = md5Hex(bookId + '-' + chapterId + '.mp3');
var innerSign = aesEcbEncryptB64(APP_VERSION + '-' + ts + '-' + innerMd5, DEVICE_KEY);
var encrypted = aesEcbEncryptB64(JSON.stringify({
  bookID: bookId, chapterID: chapterId, time: ts, sign: innerSign,
}), DEVICE_KEY);
var resp = await http.get(HOST + '/audio', {
  params: { encrypted: encrypted, time: String(ts) },
});
var data = JSON.parse(resp.body);
if (data && data.data && data.data.src) return data.data.src;
throw new Error('未找到音频URL');
```

要点：

- `aesEcbEncryptB64(明文, 密钥)` = PKCS#7 填充 + AES-ECB + base64；密钥传字符串  
  （按 UTF-8 取字节）或 `Uint8Array` 均可。
- Python `json.dumps(separators=(",",":"))` 的紧凑格式 = JS `JSON.stringify` 默认输出，  
  **不要手动拼 JSON 字符串**。

---

## 三、示例源 B：guest 授权 + 加密载荷 + 设备指纹

这类接口的典型流程：请求体和响应体都要加解密（请求用 AES-GCM 封包，响应用  
XChaCha20-Poly1305 解包）；首次调用需要用纯算法生成的设备指纹换取访客凭证；  
凭证过期（401/403）自动刷新重试。

### 1. 载荷加解密

```js
// 请求封包：[0x02] + 12字节随机nonce + reverse(GCM密文+tag) 的 hex
function encryptPayload(plaintextBytes) {
  var nonce = randomBytes(12);
  var cipherTag = aesGcmEncrypt(KEY, nonce, plaintextBytes);  // 返回 ct||tag
  return bytesToHex(concatBytes([Uint8Array.of(2), nonce, reverseBytes(cipherTag)]));
}

// 响应解包：第1字节是版本，[1..25) 是 24 字节 nonce（24 字节 → 自动走 XChaCha20）
function decryptPayload(hex) {
  var payload = hexToBytes(hex);
  var nonce = payload.subarray(1, 25);
  var body = payload.subarray(25);
  if (payload[0] === 2) body = reverseBytes(body);
  return chacha20Poly1305Decrypt(KEY, nonce,
    concatBytes([body.subarray(0, body.length - 16), body.subarray(body.length - 16)]));
}
function decryptJson(hex) { return JSON.parse(bytesToUtf8(decryptPayload(hex))); }
```

要点：`aesGcmEncrypt(KEY, nonce, data)` 的密钥/nonce 收 `Uint8Array`，返回拼好  
`ct||tag` 的 `Uint8Array`；`chacha20Poly1305Decrypt` 识别 12 字节（ChaCha20）与  
24 字节（XChaCha20）nonce；字节工具用 `hexToBytes/bytesToHex/utf8ToBytes/bytesToUtf8`。

### 2. 设备指纹（非标准 SM4 变体）

有些 app 用**自有魔改分组加密**生成设备指纹（S 盒轮函数像 SM4，但密钥扩展与状态轮转  
被改过）。这类算法**必须在脚本里忠实复现原实现**，不能用宿主的 `sm4EcbEncrypt`  
（那是 GB/T 标准 SM4，给正常接口用的）。照抄原 Python/参考实现的三段即可：

- SBOX / 轮常数表**原样照抄**（逆向算法常有实现差异，以"能跑通的原脚本"为准）；
- `struct.pack/unpack("<I")` 换成手写的 `le32()`（小端取 4 字节）与逐字节写入；
- 时间戳字符串（如 `yyyy/MM/dd HH:mm:ss`）用 `new Date()` 手工拼接。

### 3. guest 授权与凭证缓存

```js
var credCache = null;
async function getCredentials(force) {
  if (!credCache || force) credCache = await refreshCredentials();
  return credCache;
}

async function refreshCredentials() {
  var dfp = genDfp();                                   // 纯算法指纹，每次可新生成
  var resp = await http.post(BASE + '/auth/guest', {
    headers: { 'User-Agent': UA, Cookie: dfp, ... },
    body: encryptPayload(utf8ToBytes('{}')),
    timeoutMs: 15000,
  });
  if (resp.status !== 200) throw new Error('授权失败: HTTP ' + resp.status);
  var token = decryptJson(JSON.parse(resp.body).payload).auth_token;
  var session = parseSessionCookie(resp.headers['set-cookie']);  // 响应头键都是小写
  return { token: token, session: session, dfp: dfp };
}
```

要点：Python `requests` 自动解 gzip，`http` 桥同样自动处理——**不要**手动设  
`Accept-Encoding` 头。

### 4. 401/403 自动重试 + 参数反查

```js
async function postEncrypted(url, bodyBytes) {
  var cred = await getCredentials();
  var resp = await http.post(url, { headers: authHeaders(cred), body: encryptPayload(bodyBytes) });
  if (resp.status === 401 || resp.status === 403) {
    cred = await getCredentials(true);                  // 凭证失效：刷新后重试一次
    resp = await http.post(url, { headers: authHeaders(cred), body: encryptPayload(bodyBytes) });
  }
  if (resp.status !== 200) throw new Error(url + ' 失败: HTTP ' + resp.status);
  return resp;
}

// 播放接口若只认"集序号"而非章节 id，就用 chapters 阶段透传来的 order；
// 没有时再拉一次章节列表反查（逻辑同原脚本的 _chapter_id_to_idx）。
```

---

## 三·五、示例源 C：B站有声（Web API + Wbi 签名 + 防盗链 Referer 头）

**完整可运行的参考实现在 [abts-bili/](abts-bili/) 目录**（与哔哩听书APP同源接口），这里讲清它  
用到的三个通用技术点，遇到同类站点照抄套路即可。

### 1. 会话预热：先"种 Cookie"再调接口

不少站点（B站尤甚）用 Cookie 风控：没有 `buvid3/buvid4` 这类设备 Cookie，接口直接  
412。做法是首次请求前先访问一次主页拿 Set-Cookie，把要紧的头收割进本地状态，之后  
每个请求带上：

```js
var cookies = {};                       // 模块级缓存,进程存活期内复用
function harvestCookies(headers) {      // set-cookie 会被 http 桥用 ", " 拼成一个字符串
  var sc = headers && headers['set-cookie']; if (!sc) return;
  ['buvid3', 'buvid4'].forEach(function (n) {
    var m = sc.match(new RegExp('(?:^|[,;\\s])' + n + '=([^;,\\s]+)'));
    if (m) cookies[n] = m[1];
  });
}
async function ensureSession() {
  if (cookies.buvid3 && cookies.buvid4) return;
  var r1 = await http.get('https://www.bilibili.com/', { headers: { 'User-Agent': UA } });
  harvestCookies(r1.headers);
  var r2 = await http.get('https://api.bilibili.com/x/frontend/finger/spi', { headers: baseHeaders() });
  var j = JSON.parse(r2.body);
  if (j.code === 0 && j.data) { cookies.buvid3 = j.data.b_3; cookies.buvid4 = j.data.b_4; }
}
```

要点：**请求必须带浏览器 UA**（SDK 默认 UA 会 412）；连续请求间留 ≥300ms 间隔，防止触发风控。

### 2. Wbi 签名：参数排序 + md5

B站的搜索/取流接口要求 `w_rid`/`wts` 两个签名参数（公开算法，见 bilibili-API-collect）：
从 `/x/web-interface/nav` 拿 `img_key/sub_key` → 按固定重排表取 32 位 `mixin_key` →  
参数里加 `wts`（秒级时间戳）、排序、剔除 `!'()*` → `w_rid = md5(排序后query + mixin_key)`。
沙箱自带 `md5Hex`，几十行搞定，完整实现在 `abts-bili/abts.js` 的 `wbiSign()`。

### 3. 防盗链 CDN：audio 返回 `{url, headers}`（本示例的核心）

B站音频直链（upos 镜像）拉流必须带 `Referer: https://www.bilibili.com/`，否则 403。  
这是 `{url, headers}` 契约的典型场景：

```js
async audio(params) {
  var body = await apiGet('/x/player/wbi/playurl', {          // Wbi 签名接口
    bvid: params.bookId, cid: params.chapterId,
    qn: '80', fnval: '4048', fnver: '0', fourk: '1',
    try_look: '1', gaia_source: 'prefer-ua',
  }, { useWbi: true });
  var tracks = body.data.dash.audio || [];
  var best = tracks.slice().sort(function (a, b) { return b.bandwidth - a.bandwidth; })[0];
  return {
    url: best.base_url,                                        // m4s 音频直链
    headers: { Referer: 'https://www.bilibili.com/' },         // 播放器拉流时自动带上
  };
}
```

要点：

- 头是**拉流时**由播放器附上的，不是脚本自己去下载音频——脚本只负责"告诉播放器要带什么"；
- 不需要头的站点返回纯字符串即可，两种写法可以共存（老脚本零改动）；
- 直链有时效（几小时），失效后播放器会自动让脚本重新解析一次，无需自己缓存。

---

## 三·六、推荐位（发现页）与缓存

推荐位让源出现在「发现页」：用户从书架左滑到第二页，按**接口源 → 推荐位**两级选择，
点书后走主源的 `chapters/audio`。

### 1. 文件结构：配置与脚本分离

```
my-source/
├── manifest.json      ← 源里只加一行 "recommenderConfig"
├── source1.js         ← 主源（search/chapters/audio）
├── rank.json          ← 推荐位配置（id/name/entry/缓存）
└── rank.js            ← 推荐脚本（不注册源，只挂全局函数）
```

`manifest.json`：

```json
{
  "sources": [{
    "id": "mysource",
    "name": "我的源",
    "script": "source1.js",
    "capabilities": ["search", "chapters", "audio"],
    "description": "发现页上显示的源简介（可选）",
    "recommenderConfig": "rank.json"
  }]
}
```

> 也可以把推荐位直接内联成 `"recommenders": [...]`（老写法）。两种二选一；
> 同时存在时 `recommenderConfig` 生效。推荐位多时建议外置，总 manifest 不会膨胀。

### 2. rank.json：一个脚本，多个推荐位

```json
{
  "script": "rank.js",
  "recommenders": [
    {
      "id": "hot",
      "name": "热门榜单",
      "entry": "__rec_hot",
      "description": "站内播放量最高",
      "cacheMinutes": 180
    },
    {
      "id": "newest",
      "name": "最新上架",
      "entry": "__rec_newest"
    }
  ]
}
```

- `script`：脚本文件名，所有槽位继承；某槽位要用别的脚本时单独写 `script` 覆盖
- `id`：推荐位 id，会作为 `groupId` 传给脚本；同一源内不能重复
- `name`：界面上 chip 的文字（必填）
- `entry`：脚本里挂到 `globalThis` 的函数名（必填，字母/下划线开头）
- `description`：chip 下方说明（可选，≤200 字）
- `cacheMinutes`：缓存分钟数，`0` 或不写 = 不缓存，上限 10080（7 天）

### 3. rank.js：不调用 registerSource

```js
;(function () {
  'use strict';

  globalThis.__rec_hot = async function (params) {
    // params = { groupId, page, limit }
    var resp = await http.get('https://api.example.com/rank', {
      params: { section: params.groupId, page: params.page },
      timeoutMs: 15000,
    });
    if (resp.status !== 200) throw new Error('榜单请求失败: HTTP ' + resp.status);
    return (JSON.parse(resp.body).list || []).map(function (it) {
      return {
        id: String(it.id),
        bookTitle: it.title,
        bookImage: it.cover || '',
        bookAnchor: it.author || '',
        count: it.tracks || 0,
        albumId: String(it.id), // 透传给 chapters
      };
    });
  };
})();
```

**返回字段与 `search` 完全一致**。宿主会把它当成主源的搜索结果，所以点击后自动走
`jdr:<主源id>` 的 `chapters()` / `audio()`，自定义字段（`albumId` 等）走同一套透传逻辑。

**分页约定**：发现页会滑到底自动请求 `page + 1`，终止条件由宿主判断。

- 推荐位配置里的 `pageSize` 决定每页条数，也就是脚本拿到的 `params.limit`：
  - 正数（1–100）：该槽位每页固定这么多条，宿主按它请求、返回少于它即到底；
  - `0` 或不写：沿用宿主默认 30；
  - `-1`：页大小不确定，宿主不因短页终止，一直翻到空页或整页重复为止（每次到底多一次请求）。
- **服务端固定页大小小于 30 的源必须写 `pageSize`**（例如番茄榜单每页 16 条），否则第一页
  就会被当成最后一页，发现页永远只有一页。
- `pageSize` 必须**等于服务端真实每页条数**：
  - 写大了（实际 16、声明 30）：第一页 16 < 30，立刻被判到底；
  - 写小了（实际 30、声明 16）：一页被拆成两页，且 `offset` 错位（见下一条）。
- `-1` 只改变**何时停止**，不改变 `offset`：宿主仍按 `(page - 1) * 30` 传 `limit`，脚本若用
  `(page - 1) * limit` 算 `offset`，第 2 页会从第 31 条开始（第 17–30 条静默缺失）。所以页大小
  固定但未知的源，应抓一次请求确认实际条数并写死，不要用 `-1` 代替。
- `-1` 的探测最多 200 页，防止"永远返回新条目"的流把内存和请求量撑爆。
- 没有下一页时返回**空数组**，不要抛异常；只有单页请求失败才 `throw`（宿主显示「加载失败」并保留已加载内容）。
- 老脚本即使忽略 `page` 一直返回同一批，也会因「整页重复」停止，不会被无限请求。

### 4. 缓存语义（按推荐位独立）

- `cacheMinutes: 180`：首次拉取后缓存 3 小时；有效期内再次点该推荐位，
  **不发请求、不启动 JS 引擎**，直接用缓存（日志 `[discover-cache] hit ...`）
- 过期后自动重新拉取并覆盖
- 每个推荐位独立配置，不写的槽位始终实时拉取
- 缓存在内存里，APP 进程被系统杀掉后失效（下次重新拉一次）
- 重新导入/更新扩展包会自动失效（缓存键包含安装时间）

### 5. 常见错误

| 现象 | 原因 |
| --- | --- |
| 发现页没有你的源 | 源没声明 `recommenders`，或 `recommenderConfig` 指向的文件没打进包 |
| 报「推荐脚本缺少 \_\_rec\_xxx」 | `entry` 名字与脚本里 `globalThis.xxx` 不一致 |
| 报「推荐配置文件不存在」 | 写了 `recommenderConfig` 但打包时漏了该 JSON |
| 点书进章节报错 | 推荐结果没带 `albumId`（或主源 chapters 依赖的其他透传字段） |
| 一直转圈/超时 | 推荐接口本身慢：缩短单次超时并重试，或给该槽位加 `cacheMinutes` |

---

## 三·七、HLS 播放列表（m3u8）

`audio` 也可以直接返回 m3u8 地址，播放器会按 HLS 解析清单、拉分片、解密密钥，
契约不变（还是 `{url, headers}`），脚本不用自己拼分片：

```js
async audio(params) {
  var detail = await apiGet('/book/' + params.bookId + '/chapter/' + params.chapterId);
  return {
    url: detail.data.play_url,                                 // .../index.m3u8?sign=...
    headers: { Referer: 'https://example.com/' },              // 清单、分片、key 都会带
  };
}
```

识别规则：URL 路径以 `.m3u8`（或 `.m3u`）结尾，忽略 query 与 fragment，
带签名参数的 `index.m3u8?sign=...` 同样识别。纯字符串返回也支持。

要点：

- **headers 的覆盖范围**：源返回的 headers 会附加到清单、分片（`.ts` / `.m4s` / `.aac`）
  和 AES-128 的 key 请求。分片在别的 host 时，同主域（`a.cdn.com` 与 `b.cdn.com`）
  仍会带上；跨主域只在当前仅有一个 HLS 章节播放时兜底，避免把 referer/cookie 发给无关站点。
- **相对路径**：清单里的相对分片、相对 key 都基于 m3u8 的真实地址解析，脚本不用转成绝对地址。
- **时长**：HLS 的真实时长来自清单的 `#EXTINF`，`chapters` 不返回 `duration` 也能显示正确进度；
  列表里的占位时长会在播放后回写。
- **过期自愈**：清单链接过期（401 / 403 / 404 / 410）时，播放器会让脚本重新解析一次并原地重建，
  播放位置保持不变，每次播放最多 2 次，避免源一直下发死链时反复重试。
- **直播清单**（缺 `#EXT-X-ENDLIST`，电台 / 电视直播）：**能播**。App 会自动识别
  直播态——播放页显示「直播中」红点、不显示进度条、隐藏快进快退、不记录播放位置。
  电台类源建议每台一本「书」、只有一集「直播」，`chapters` 的 `duration` 填 `0`。
- **离线缓存**：HLS 章节不支持离线缓存（缓存任务会跳过，且不算失败）。直播源请在
  `description` 里写明"不支持下载"，避免用户以为缓存坏了。
- **不支持的**：DRM（Widevine / FairPlay）。
- **鉴权**：自有服务器的 m3u8 不需要在 headers 里塞 token —— App 里配置的服务器地址 + token
  会自动以 `Authorization: Bearer` 附加，且只发给该服务器的域名；源里显式写的 `Authorization` 优先。

---

## 三·八、登录（账号态与 Cookie 共享）

付费章节、会员内容、需要账号的搜索接口，都要先把用户的登录态拿进来。
做法是在 `registerSource` 里声明三个字段 + 实现一个 `checkLogin()`，**`.jdr` 格式不用改**，
manifest 里给源加上 `"login"` 能力即可（不写 `login` 也能用，只是插件页不显示登录按钮）。

### 1. 契约

```js
registerSource({
  id: 'mysource',

  loginUrl: 'https://example.com/login',        // 手机版登录页，App 内 WebView 打开
  loginDesktop: false,                           // 该页面需要桌面 UA 才正常渲染时设 true
  loginAltUrl: 'https://example.com/login?web',  // 可选：备用页（一般填电脑版）

  async checkLogin() {
    const resp = await http.get('https://example.com/api/me', { timeoutMs: 15000 });
    if (resp.status !== 200) throw new Error('还没有登录');
    const me = JSON.parse(resp.body);
    if (!me || !me.nickname) throw new Error('还没有登录');
    return me.nickname;      // 返回字符串 ⇒ 插件页显示「已登录 <昵称>」
  },
})
```

- `checkLogin` 也可以 `return true`（不显示昵称），**抛错即判定未登录**，错误文案会原样显示给用户。
- 用户点右上角「完成登录」时：宿主先 `CookieManager.flush()`，再把该页面的 Cookie 头交给引擎，
  由 `checkLogin` 用来请求「当前用户」接口。**密码永远不经过宿主**，宿主只读 Cookie。
- `loginAltUrl` 存在时，登录页顶部会出现「电脑版 / 手机版」切换，并自动配桌面 UA。
  用于对抗「打开 App 才给登录」的站点 —— 这类站点的电脑版页面通常还能登。
  另外宿主会自动隐藏页面上文字含「APP 授权登录 / 打开 APP」的浮层，避免它盖住真正的登录按钮。

### 2. Cookie 自动注入，不用自己拼

登录成功后，该源的 Cookie 会按 **源 id 隔离**存起来（A 源读不到 B 源的），
之后同一源的所有 `http.get / http.post` **自动带上**，包括：

- 只按域名和路径匹配，不会发给无关站点
- 服务端 `Set-Cookie` 会写回，所以会话轮换不用管
- 脚本里显式写了 `Cookie` 头时，**以脚本为准**（不会被罐里的覆盖）

需要手动读 Cookie（比如放到 query 或签名里）时用：

```js
const cookie = cookies('https://example.com/');   // 同步，返回 'a=1; b=2' 或 ''
```

### 3. 持久化设置：`getPref` / `setPref`

长时间运行的 token（蜻蜓 FM 这类需要续期的）不要塞进 `cookies`，用设置项存：

```js
const saved = getPref('token');            // 同步，未设置返回 null
if (!saved) {
  const token = await loginByApi();
  setPref('token', token);                 // 传 null 删除
}
```

三个函数在**旧版宿主上不存在**，脚本要么 `typeof` 判断，要么放在 `checkLogin` 里——
登录页本身只在声明了 `loginUrl` 的源上出现，不会影响老用户。

```js
if (typeof cookies === 'function') {
  const c = cookies(HOST);
}
```

### 4. 三个高频坑

| 现象 | 原因 / 处理 |
|---|---|
| 网页里明明登录了，`checkLogin` 却报未登录 | 登录页在 `m.example.com`、校验接口在 `www.example.com`。宿主已按可注册域（`example.com`）存 Cookie，若仍失败，确认接口是同一主域；跨主域（如 `example.com` ↔ `example.net`）本来就共享不了 |
| 播放地址解密失败 `Illegal base64 character 0x5f` | 密文是 **URL-safe base64**（含 `-` / `_`）。宿主已同时支持两种字母表，但如果你自己在外层又 `base64Decode` 了一次，要先把 `-` `_` 换成 `+` `/` |
| AES 密钥对不上 | 站点给的 key 常是 **hex 串**，要 `aesEcbDecrypt(url, hexToBytes(KEY))`；直接传字符串时宿主会按 UTF-8 文本处理 key，结果完全不同 |

### 5. 付费/会员章节怎么标

章节接口一般会返回 `isFree` / `isAuthorized` / `price` / `displayPrice`，源可以把它们拼进标题：

```js
const needPay = t.isFree === false && t.isAuthorized === false;
const price = t.displayPrice ? String(t.displayPrice).replace('/集', '') : '';
title: (needPay ? `[${price || '付费'}] ` : '') + t.title,
```

**注意用 `=== false` 而不是 `!t.isFree`**：有的接口对已登录用户返回精简结构，字段直接缺失，
`!undefined` 为 `true` 会把所有章节误判成免费。另外优先选字段最全的那个接口做主接口。

### 6. 加密原语补充：AES-CBC 与 RSA

`aesEcbEncrypt/Decrypt` 之外，宿主还提供 CBC 与无填充 RSA，够拼出网易云 `weapi` 这类签名：

```js
const iv = utf8ToBytes('0102030405060708');

// AES-CBC（PKCS#5），第三个参数是 IV
const cipher = aesCbcEncrypt(utf8ToBytes(JSON.stringify(payload)), utf8ToBytes(key), iv);
const b64 = base64Encode(cipher);              // 送接口的 params
const plain = bytesToUtf8(aesCbcDecrypt(cipher, keyBytes, iv));

// RSA 无填充（m^e mod n），modulus / exponent 都用 hex
const block = rsaEncrypt(utf8ToBytes(reversedSecret), MODULUS_HEX, '010001');
const encSecKey = bytesToHex(block);           // 长度 = 模数字节数 × 2
```

`weapi` 的组成就是：`CBC(text, 预设key) → base64 → CBC(上式, 随机16位key) → base64` 作 `params`，
`RSA(随机key 反转)` 作 `encSecKey`。宿主只给原语，拼装留在脚本里。

> 不过网易云有一条更省事的路：旧版明文接口 `https://music.163.com/api/search/get?type=1009`
> （电台搜索）、`/api/dj/program/byradio`（节目）、`/api/song/enhance/player/url`（播放地址）
> 目前仍然可用且**不需要登录、不需要 weapi**，第三方源优先用它。

---

## 三·九、HTML 站点（没有 JSON 接口时）

整站是列表页的站点（PTCMS / CMS 类）没有 API，用 `htmlSelect` 抓。选择器在宿主侧由
jsoup 执行，脚本只声明「要哪些字段」，DOM 不过 JNI 边界：

```js
async search(params) {
  var url = HOST + '/search.php?q=' + encodeURIComponent(params.keyword);
  var page = await http.get(url, {
    headers: { 'User-Agent': UA, 'Referer': HOST + '/' },
    timeoutMs: 15000,
  });
  if (page.status !== 200) throw new Error('搜索失败 HTTP ' + page.status);

  return htmlSelect(page.body, {
    list: '.book-list li',       // 每行一个元素
    base: url,                    // 相对链接按这个页面地址补全
    fields: {
      id: 'a@href',               // 选择器@属性
      bookTitle: 'h3@text',
      bookImage: 'img@data-src',  // 懒加载图片常在这里
      bookAnchor: '.author@text',
    },
  });
}
```

字段语法（`fields` 的值）：

| 写法 | 含义 |
|---|---|
| `"h3@text"` | 在行内找到 `h3`，取文本 |
| `"a@href"` | 取属性；`href` / `src` / `data-src` / `data-original` / `poster` 会自动补成绝对地址 |
| `"h3"` | 等价于 `h3@text` |
| `"@text"` | 取**行元素自身**的文本 |
| `"@html"` / `"@outerHtml"` / `"@ownText"` | 内联 HTML / 含自身标签 / 仅直接文本 |

`htmlText(html)` 把整页转纯文本（简介、标签这类场景）。

**四个坑：**

1. **匹配 0 条不报错**，返回 `[]`。先 `log(html.slice(0, 300))` 看真实结构，别硬猜选择器。
2. **懒加载图**：列表页的 `src` 往往是占位图，真实地址在 `data-src` / `data-original`，两个都试。
3. **相对链接**：一定传 `base`（通常就是当前页 URL），否则拿到的 `/book/1` 播放器用不了。
4. **结构随站点改版失效**，这是抓取类源的固有成本；选择器写得越宽（用 class 而非 `nth-child`）越耐改。

---

## 三·十、分页限流（`sleep` 与空响应处理）

`chapters` 要在脚本内翻页拉完整本，但不少站点对**连续请求**限流。宿主提供
`sleep(ms)`：**异步**等待若干毫秒（挂起当前脚本的协程，不阻塞引擎线程），参数会被
截到 0–5000ms：

```js
await sleep(3000);   // 等 3 秒再发下一页请求
```

分页循环的标准写法（以实测过的网易云 `dj/program/byradio` 电台节目接口为原型）：

```js
var pageSize = 100;                        // 先试出服务端单页上限，写死这个值
var out = [];
var emptyRetries = 0;
for (var page = 0; page < 60; page++) {
  var resp = await http.get(API + '/list', {
    params: { limit: pageSize, offset: page * pageSize },
    timeoutMs: 15000,
  });
  var list = resp.status === 200 ? (JSON.parse(resp.body).list || []) : [];
  if (!list.length) {
    // 空页有两种可能：真的翻完了，或被限流。先重试再下结论。
    if (emptyRetries < 3 && page > 0) {    // 第一页就为空是真没数据，不重试
      emptyRetries++;
      await sleep(6000);
      page--;                              // 原地重试同一页
      continue;
    }
    if (!out.length) throw new Error('列表拉取失败（接口限流），请稍后重试');
    break;                                 // 已有数据：当翻完了，把前面的先给用户
  }
  emptyRetries = 0;
  list.forEach(function (it) {
    out.push({ chapter_id: String(it.id), title: it.name, order: out.length + 1 });
  });
  if (list.length < pageSize) break;       // 短页 = 正常到底
  await sleep(page % 4 === 3 ? 5000 : 350); // 每几页歇一次，降低触发频控的概率
}
return out;
```

要点：

- **单页 `limit` 有服务端硬上限**：请求超出上限的值（实测某接口 `limit=200/500`
  均如此），很多接口**不报错、直接返回空 body**——静默失败，不会走你的错误分支。
  抓包确认真实上限后写死，不要自己往上加。
- **空响应 ≠ 翻完了**：限流常表现为"连续第 N 次请求返回空 body"，而非 4xx/5xx。
  上面例子的逻辑：空页 → 最多重试 3 次（每次 `sleep` 几秒）→ 仍空则**已有数据就
  当翻完**（让用户至少能听前面的）、一条没有才抛错提示稍后再试。
- **`offset` 通常没有上限**，卡的是频次不是数据量——几千集的长列表可以拉完，前提是
  循环里主动 `sleep` 降速。换域名、带登录态一般解不了 IP 级频控，不要指望。
- 只有第一页（`page === 0`）就为空通常是真的没数据，直接返回空或抛错，不要进重试分支。

---

## 三·十一、字幕（subtitles 阶段，可选）

源站能拿到章节文稿/字幕时可以实现这个阶段，播放页就会出现「左滑看字幕」入口；
不实现则完全不影响源的其他功能。

1. manifest 里给源声明能力：`"capabilities": ["search", "chapters", "audio", "subtitles"]`
2. 脚本里实现 `subtitles(params)`：

```js
async subtitles(params) {
  // params = { bookId, chapterId, ...chapters透传字段 }
  var resp = await http.get(HOST + '/transcript/' + params.chapterId, { timeoutMs: 15000 });
  if (resp.status !== 200) throw new Error('字幕获取失败: HTTP ' + resp.status);
  var data = JSON.parse(resp.body);
  return (data.cues || []).map(function (cue) {
    return { start: cue.begin, end: cue.finish, text: cue.line }; // 毫秒
  });
}
```

- 返回 `[{ start, end, text }]`，时间一律**毫秒**、相对本章开头；`end` 可省略
  （自动用下一条的 `start` 补齐，最后一条缺省按 4 秒显示）。
- 本章没有字幕就返回 `[]` 或 `null`，界面会显示「本集暂无字幕」，不算错误。
- 时间轴必须相对本章：源站给的是全专辑绝对时间时，减去本章开始时间再返回。
- **沙箱里没有 VTT/SRT 解析全局**（宿主的字幕解析器只服务内置在线源，不暴露给脚本）：
  源站给的是 `.vtt` / `.srt` 文件时，脚本要把时间行自行拆成毫秒再返回。时间行格式为
  `00:01:23,450 --> 00:01:25,000`（VTT 的毫秒分隔符是 `.`，SRT 是 `,`），用正则逐条
  匹配时间行、把其后的文本行拼成 `text` 即可。

---

## 四、打包成 .jdr

一个源包 = 一个目录（**一个包可以装多个接口**，`sources` 数组每项一个）：

```
my-source/
├── manifest.json      ← 包描述 + 源声明
├── source1.js         ← sources[].script 指向的脚本（可多个）
├── source2.js
├── rank.json          ← 推荐位配置（可选，recommenderConfig 指向它）
└── rank.js            ← 推荐脚本（可选，不注册源）
```

单源 manifest：

```json
{
  "id": "com.example.mysource",
  "name": "我的接口源",
  "version": "1.0.0",
  "author": "you",
  "description": "一句话描述",
  "allowInsecure": false,
  "sources": [{ "id": "mysource", "name": "我的源", "script": "source1.js",
                "capabilities": ["search", "chapters", "audio"] }]
}
```

多接口合一（一个包两个源、两个脚本，导入后搜索页出现两个源 chip，可单独开关）：

```json
{
  "id": "com.example.collection",
  "name": "接口源合集",
  "version": "1.0.0",
  "sources": [
    { "id": "sourcea", "name": "源A", "script": "source1.js",
      "capabilities": ["search", "chapters", "audio"] },
    { "id": "sourceb", "name": "源B", "script": "source2.js",
      "capabilities": ["search", "chapters", "audio"] }
  ]
}
```

id 规则：

- 包 `id`：小写字母/数字开头，只能含 `a-z 0-9 . _ -`，2–64 位；随意起名，全局唯一。  
  同一包 id 用于更新，发布新版时请递增 `version`。
- 源 `id`（`sources[].id`）：**全局唯一**，即路由键 `jdr:<源id>`；必须与脚本里  
  `registerSource({ id })` 完全一致。同一源 id 不能同时存在于两个已导入的包。

- 源 `id` 长 1–64 位，以小写字母或数字开头，只能含 `a-z 0-9 _ -`。`sources` 至少一项。可声明的能力为 `search`、`chapters`、`audio`、`login`、`subtitles`、`chapterPaging`。旧宿主可能拒绝未知能力，兼容旧版时请另备完整列表包。
- 源与推荐位的 `description` 各最多 200 字符。推荐入口 `entry` 需匹配 `^[A-Za-z_][A-Za-z0-9_]*$`，`cacheMinutes` 范围为 0–10080。
- 包体最多 20 MiB，ZIP 最多 64 个条目，解压后每个文件最多 5 MiB，合计最多 32 MiB。运行时沙箱单次 HTTP 响应上限为 10 MiB，单次请求默认超时 30 秒。

在仓库根目录任选以下入口。两种入口共用 Python 3.9+ 的打包逻辑，按 manifest 引用收集源脚本、推荐配置和推荐脚本。无推荐位时请移除未使用的引用。

```bash
# Python 3.9+
python scripts/pack_jdr.py my-source my-source.jdr

# Kotlin 运行器 + Python 3.9+
kotlin scripts/pack_jdr.main.kts my-source my-source.jdr
```

手动打包时，仅将 `manifest.json` 和引用的文件按相对路径压缩为 ZIP，再改后缀为 `.jdr`。确保 `manifest.json` 在根目录，排除旧包、测试和说明文件。手动压缩会跳过打包工具的校验，最终以 App 导入和运行结果为准。

## 五、导入与验证

1. 把 `.jdr` 传到手机 → 播放器 **设置 → 接口源 → 导入 .jdr 文件**；或把文件放到任意  
   http(s) 服务器上，用 **从链接导入** 填 URL。
2. 管理页能看到包名/版本/作者，每个源有启用开关（`jdr:源id` 就是路由键）。
3. 回到搜索页输入关键词——顶部出现你的源 chip，选中即用本地接口搜索；  
   点结果 → 章节弹窗 → 加入书架 → 播放。
4. 出错时信息以 Snackbar 显示；脚本里 `log(...)` 的内容在  
   `adb logcat | grep "jdr:"` 可见。
5. 分页源验证首批、续取、失败重试和结束游标。音乐源切换两首不同封面的歌曲，检查歌手和封面。逐首模式还要验证手动下一首和自然播完。
6. 结束 App 进程并重新打开，从书架直接播放并打开字幕，确认没有附加字段也能恢复。若音频返回了 `headers`，手动验证时带齐请求头，以实际 GET 和播放结果为准。

## 六、常见坑

| 现象                        | 原因                                                                   |
| ------------------------- | -------------------------------------------------------------------- |
| "脚本注册的 id(x) 与配置的(y) 不一致" | `registerSource({id})` 与 manifest 的 `sources[].id` 不一致               |
| "源 id xxx 已被其他扩展包占用"      | 源 id 全局唯一，换一个或先卸载旧包                                                  |
| "manifest.id 非法"          | 包 id 含大写/中文/空格/斜杠，只允许 `a-z 0-9 . _ -`                                |
| 搜索没结果也没报错                 | `resp.status` 没判断，或 JSON 层级取错（先 `log(resp.body.slice(0,200))`）       |
| 签名/加密对不上                  | 拼接顺序、时间戳是**秒**还是毫秒（`timestamp()` 秒 / `timestampMs()` 毫秒）、JSON 是否紧凑格式 |
| 章节只显示前 30 / 50 集            | 未声明分页能力的源需一次返回完整列表；分页源检查 `chapterPaging`、返回对象和 `nextCursor`，仅显示当前窗口是预期行为（见「3. 章节」） |
| 章节透传字段拿不到                 | 确认上一阶段返回对象里确实带了该字段（透传缓存只在进程内，脚本要做兜底）                                 |
| 证书报错                      | 源站证书链损坏时在 manifest 加 `"allowInsecure": true`（只影响该包）                  |
| 播放时 403 / 搜索有结果但无法播放      | CDN 防盗链：audio 改返回 `{url, headers:{Referer:...}}`（见示例源 C），release 版看不了脚本日志，需 debug 版排障 |
| 日志只拉了清单几 KB 就没声          | audio 返回的是 m3u8 但没被识别为 HLS：确认 **URL 路径**以 `.m3u8` 结尾（`?file=x.m3u8` 这种 query 里的后缀不算） |
| HLS 能拉清单但分片/key 报 403     | 分片或 key 在另一个主域，headers 不下发：把 key 放回清单同域/相对路径，或在 `headers` 里补齐该 CDN 需要的 Referer/Cookie |
| 直播播放时进度来回跳              | 源是直播流（清单无 `#EXT-X-ENDLIST`）：新版 App 会自动显示「直播中」并隐藏进度条；确认 `chapters` 的 `duration` 填了 `0` |
| 接口 412 / 搜出来全是空           | 站点 Cookie 风控：先访问主页预热 Cookie（见示例源 C 第 1 点），并确认 UA 是浏览器 UA、请求间隔 ≥300ms  |
| 想看请求长什么样                  | 脚本里 `log(url)`、`log(resp.body.slice(0, 200))`，Logcat 过滤 `jdr:`（**debug 版 APK 才有**） |
| 章节拉到一半就断，或报「列表拉取失败」     | 分页接口限流：连续请求后返回空 body（静默失败，不是报错）。按「三·十」在循环里加 `await sleep(...)` 降速，空页先重试几次再判定到底；单页 `limit` 别超过服务端上限 |
