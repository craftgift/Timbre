# 接口源开发套件（.jdr）

先看[目录导航](#目录导航)和[三步上手](#三步上手)。以下命令在仓库根目录运行，需要 Python 3.9+，离线运行 JS 需要 Node 18+。

```sh
python scripts/validate_jdr.py samples/music-source
node scripts/test_source.cjs samples/music-source SDK
python scripts/pack_jdr.py samples/music-source music.jdr
python scripts/validate_jdr.py music.jdr
```

在 App 导入后选择「SDK 音乐」，搜索 `SDK`。通用示例的音频和图片地址是占位符，实际播放需换成可用资源。
只对可信脚本运行 Node 工具，Node 的 vm 不提供安全隔离。可在关键词后追加本地 JSON 文件路径来模拟 HTTP，示例为
`{"GET https://example.com/books?page=1":{"status":200,"headers":{},"body":"[]"}}`。离线测试不能确认真实网络、解码或 QuickJS 兼容性。

## 🤖 AI 一键编写接口源

不想手写？把下面的提示词**整段复制**给任意 AI（ChatGPT / Claude / Gemini 等），并在末尾追加你目标站点的  
**接口信息**（抓包或接口文档：搜索/章节/音频三个接口的 URL、方法、参数、请求头、签名加密算法、响应 JSON 示例），  
AI 会直接产出 `manifest.json` + 源脚本两个文件，按 [三步上手](#三步上手) 打包导入即可。  
写好后建议先用下方「AI 一键验证」提示词实测一遍再导入。

<details>
<summary><b>点开复制完整提示词</b></summary>

```text
你是 Timbre 播放器「接口源」的开发专家。请根据我在末尾提供的接口信息，编写一个完整可用的
接口源，直接输出两个文件的完整内容（不要省略、不要留占位符）：
  1. manifest.json —— 包描述 + 源声明
  2. 源脚本 xxx.js

【运行环境】
脚本运行在播放器内置的 QuickJS 沙箱：支持现代 JS 语法（async/await、箭头函数、模板字符串），
但没有 DOM、fetch、XMLHttpRequest、setTimeout；网络只能用下面的 http 桥，其他能力只用
下面列出的沙箱全局函数。

【脚本结构】
;(function () {
  'use strict';
  registerSource({
    id: 'mysource',                 // 必须与 manifest 里 sources[].id 完全一致
    async search(params) { ... },    // 搜索
    async chapters(params) { ... },  // 章节
    async audio(params) { ... },     // 音频直链
    // async subtitles(params) { ... }, // 可选第四阶段：字幕/文稿，声明 "subtitles" 能力后生效
  });
})();
任一阶段失败都 throw new Error('中文原因')，会显示在界面上；调试输出用 log(...)。

【三阶段契约】
- search 入参 { keyword, page, limit }
  返回 [{ id: '字符串', bookTitle, bookImage?, bookAnchor?, bookDesc?, count?, heat?, ...自定义字段 }]
- chapters 入参 { bookId, page, size }（已合并 search 返回的自定义字段）
  返回 [{ chapter_id: '字符串', title, order?, duration?, artist?, cover?, ...自定义字段 }]
  duration 用秒，artist（别名 anchor）和 cover 是单曲歌手和封面，专辑级用 bookAnchor 和 bookImage。
   （默认完整列表模式：App 不会为章节翻第二页；params.size=0 表示不限，
    源站分页要在脚本内部循环拉完，限流接口在循环里 await sleep(...) 节流、
    空页先重试再判定到底（见指南「三·十、分页限流」）；同一 chapter_id 只返回一次、
    order 连续。直播章节（电台 / 电视直播）duration 填 0：App 会按直播处理，
     不显示进度条、不记录播放位置。）
   可选通用分页：manifest sources[] 的 capabilities 加 "chapterPaging"，同级添加
   "chapterPagingOptions": {"pageSize": 1, "prefetchDistance": 0}。
   此时 chapters 入参额外有 cursor（首批无此字段），返回
   {items:[...章节对象...], nextCursor:"下一批游标", isStream:false}。
   每批 items 不超过 params.size。page 从1开始；nextCursor 为null/缺省/空串表示结束。
   pageSize 1..100，prefetchDistance 0..100；默认30/5。1/0每次只加载一首，
   播完或手动下一集才续取；大列表可选择批量预取。推荐流允许 order 重置时用 isStream:true。
   有限列表的 order 必须是递增绝对位置，ID稳定且唯一。详见 chapter-paging.md、paged-source/。
- audio 入参 { bookId, chapterId }（已合并 chapters 返回的自定义字段）
  返回 'https://....mp3'
    或 { url: 'https://...' }
    或 { url: 'https://...', headers: { Referer: '...', 'User-Agent': '...' } }
    或 { url: 'https://.../index.m3u8', headers: { Referer: '...' } }   // HLS 播放列表
  第三、四种用于防盗链 CDN 站点：这些头由播放器在拉流时自动携带，脚本不要自己下载音频。
  url 路径以 `.m3u8` 结尾时播放器按 HLS 拉分片、解密 AES-128 密钥，headers 会同时作用于
  清单、分片和 key 请求（详见开发指南「三·七、HLS 播放列表」）。
- subtitles 入参 { bookId, chapterId }（已合并 chapters 返回的自定义字段）——可选阶段，
  仅当 manifest capabilities 里声明了 "subtitles" 才会被调用，声明后播放页出现
  「左滑看字幕」入口。
  返回 [{ start, end, text }]：时间一律毫秒、相对本章开头；end 可省略（宿主自动用
  下一条的 start 补齐，最后一条缺省按 4 秒显示）。
  本章没有字幕返回 [] 或 null，界面显示「本集暂无字幕」，不算错误，不要 throw。
  源站给的是 .vtt/.srt 文件时沙箱没有解析器，脚本需用正则把时间行自行拆成上述结构
  （详见开发指南「三·十一、字幕」）。
- 跨阶段只透传顶层 JSON 基本值，宿主基础参数优先。章节缓存仅在进程内保留最多 200 条。
  重启或淘汰后要能靠稳定 ID 重新解析。audio 缺少 order 时宿主可补正数集号。

【沙箱全局 API】
- 网络：await http.get(url, { params, headers, timeoutMs })
        await http.post(url, { params, body, json, headers, timeoutMs })
  返回 { status, headers, body }。params 自动 URL 编码拼 query；json 自动序列化并设
  Content-Type；body 传字符串或 Uint8Array；响应自动解 gzip；响应 headers 键全小写
  （多个 set-cookie 被用 ", " 拼成一个值）；不要手动设 Accept-Encoding。
  单次响应限 10 MiB，默认请求超时 30s，
  可用 timeoutMs（毫秒，整个请求的总时长）按需放宽或收紧；慢源重试多个地址时注意
  给单个请求设小的 timeoutMs，失败总时长自己算好。
- 摘要：md5Hex(s)、sha256Hex(s)、hmacSha256Hex(key, s)
- 编码：base64Encode / base64Decode / base64ToUtf8、hexToBytes、bytesToHex、
  utf8ToBytes、bytesToUtf8、urlEncode、urlDecode
- 加密：aesEcbEncryptB64(明文, 密钥) / aesEcbDecryptB64（PKCS#7 + base64，密钥传字符串
  或 Uint8Array）；aesGcmEncrypt(key, nonce, data) / aesGcmDecrypt（GCM 返回拼好 ct||tag
  的 Uint8Array）；chacha20Poly1305Encrypt / Decrypt（nonce 12 字节 = ChaCha20，
  24 字节 = XChaCha20）；sm4EcbEncrypt / sm4EcbDecrypt（GB/T 标准 SM4）
- 杂项：timestamp()（秒）、timestampMs()（毫秒）、randomBytes(n)（Uint8Array）、log(...)
- 限速/延时：`await sleep(ms)`（毫秒，0–5000，宿主侧异步挂起、不阻塞引擎；
  分页循环限流用它，写法见开发指南「三·十」）。沙箱里没有 setTimeout/setInterval。

【manifest.json 格式】
{
  "id": "com.example.demo",      // 小写字母/数字开头，仅 a-z 0-9 . _ -，全局唯一
  "name": "包显示名",
  "version": "1.0.0",
  "author": "作者",
  "description": "一句话描述",
  "allowInsecure": false,         // 仅源站证书链损坏时设 true
  "sources": [{
    "id": "mysource",             // 全局唯一，与脚本 registerSource({id}) 一致
    "name": "搜索页 chip 显示名",
    "script": "xxx.js",           // 包内脚本文件名
    "capabilities": ["search", "chapters", "audio"]
    // ↑ 有字幕/文稿阶段时加 "subtitles"；要登录按钮时加 "login"（并实现 loginUrl + checkLogin）
  }]
}

【编写要求】
1. 严格按我提供的接口信息实现：参数拼接顺序、加密签名算法、时间戳单位（秒/毫秒）
   都不要改动。响应字段名必须以我粘贴的真实响应 JSON 为准：哪类接口缺响应示例，
   先向我要；我确实给不出时，才允许按常见命名做宽兜底，并在注释里标注这是假设。
2. 每个阶段先检查 resp.status，非 2xx 抛出带状态码的中文错误；解析前用
   log(resp.body.slice(0, 200)) 输出响应片段便于排障。
3. Web 类站点带浏览器 User-Agent；需要 Referer / Cookie 的按接口信息带上；站点有 Cookie
   风控时，先请求一次首页收割 Set-Cookie 再调接口。
4. 输出代码前，先列出三个阶段各自依赖的响应字段路径清单（例如
   search ← data.bookData[] 的 id/bookTitle；audio ← 根层 src），便于我人工核对。
5. 只输出两个文件的完整代码（用注释或文件名标注哪个是哪个），不要输出解释性文字。

========== 接口信息（抓包/文档资料粘贴在下面）==========

（在这里粘贴：站点首页地址、搜索/章节/音频接口的完整 URL、请求方法与参数、
请求头、签名或加密算法说明；每个接口再附一条抓包到的完整响应 JSON（Response 原文）。
响应示例是字段解析的唯一依据——只给接口不给返回值，AI 只能按常见命名猜，多半会对不上。
确实给不出响应时，写完务必用「验证提示词」实测一遍。）
```

</details>

## 🧪 AI 一键验证接口源

写好的源**导入前先实测一遍**——尤其当你当初只给了接口、没给响应 JSON 时，AI 写出的解析  
多半对不上真实字段（表现为搜索 0 条、章节空、播放报错）。把下面的提示词复制给**能执行代码的 AI**  
（Claude Code / ZCode / 带 Code Interpreter 的 ChatGPT 等；纯聊天 AI 只能做静态检查，实测不了），  
附上你的脚本全文和一个测试关键词，它会搭一个沙箱测试桩真调接口、跑完三阶段、定位字段错位并修复。  
修完重新打包导入即可。

<details>
<summary><b>点开复制完整提示词</b></summary>

```text
你是 Timbre 播放器「接口源」的调试专家。我给你一个接口源脚本，请在真实接口上
验证它能否跑通，找出问题并修复，最后输出修复后的完整脚本。
前提：你必须能实际运行代码（编写并执行 Node 脚本）；如果没有执行环境，就只做
第一步的静态检查，并明确告诉我"无法实测"。

【我将提供】
1. manifest.json、源脚本及引用的推荐配置和脚本，缺清单时先索取，不能猜分页模式
2. 一个测试用的搜索关键词
3. （可选）接口抓包/文档资料

【第一步：静态契约检查】
- manifest.sources[].id 必须与脚本里 registerSource({ id }) 完全一致
- search / chapters / audio 三个 async 函数齐全；失败路径 throw new Error
- 只使用沙箱提供的全局函数（即第二步测试桩要模拟的那些：http、log、urlEncode、
  timestamp、md5Hex、aesEcb… 等；沙箱里没有 fetch、setTimeout、DOM）
- 阶段入参：search={keyword,page,limit}；chapters={bookId,page,size,+search自定义字段}；
  audio={bookId,chapterId,+chapters自定义字段}
- 阶段出参：search→[{id:'字符串',bookTitle,...}]；chapters→完整数组或下述分页对象；
  audio→'http...' 字符串 或 {url} 或 {url,headers}
先列出发现的全部契约问题，修掉再进入实测。

【第二步：真实接口实测（Node 测试桩）】
写一个临时 .mjs 测试桩（Node 18+，内建 fetch，无需装依赖），对齐 Timbre 沙箱行为：
- globalThis.registerSource = (s) => { src = s }
- globalThis.log = (...a) => console.log('[log]', a.join(' '))
- globalThis.urlEncode/urlDecode = encodeURIComponent/decodeURIComponent
- globalThis.timestamp/timestampMs = 秒/毫秒时间戳
- globalThis.http = { get(url,opts), post(url,opts) }：用 fetch 发真实请求
  （opts.headers 原样带上），返回 { status, headers, body }：headers 收集为
  "键全小写、同名值用 ', ' 拼接"的普通对象，body 为响应原文文本；
  若脚本用到 opts.params/json/body，按 Timbre 语义实现（params 拼 query 并 URL 编码；
  json 序列化为请求体并设 Content-Type）
- 脚本若还用到其他沙箱全局（md5Hex/sha256Hex/hmacSha256Hex/base64Encode/Decode/
  hexToBytes/bytesToHex/utf8ToBytes/bytesToUtf8/aesEcb*/aesGcm*/chacha20*/sm4*/
  randomBytes），用 node:crypto 等价实现为同名全局；`sleep(ms)` 用
  `await new Promise(r => setTimeout(r, Math.min(ms, 5000)))` 等价实现。
  `htmlSelect/htmlText` 依赖宿主侧的 jsoup 解析，测试桩无法等价模拟——用到它们的
  脚本只做静态契约检查和请求层实测，HTML 解析结果需人工核对。
然后 import 加载脚本，按完整链路执行并打印每步结果：
① search({keyword, page:1, limit:20}) → 命中数量 + 前 3 本的 id/bookTitle
② 取首个结果的简单字段，忽略数组和对象，再合并宿主参数（同名时宿主优先）。
   未声明 chapterPaging 时调用 chapters({ ...extras, bookId, page:1, size:0 })，检查完整数组。
   已声明时用 chapterPagingOptions.pageSize（默认 30），预取距离默认 5，单首模式为 1/0。
   page 从 1 开始，首批不传 cursor。检查 items 数组长度不超过 size，isStream 若有须为布尔值。
   nextCursor 为非空字符串时传给下一次 cursor，并递增 page，最多抽查 3 页。缺省、null、空串结束。
   记录每页章数、chapter_id/title、artist/anchor、cover。有限列表核对稳定 ID 和递增顺序。
③ 取首章简单字段合并进 audio({ ...extras, bookId, chapterId })。缺 order 且有正数集号时补上。
   再去掉缓存字段复测冷启动。报告直链类型，不输出敏感请求头或带签名的完整 URL。
④ 带 audio.headers 中的全部播放头，用限制读取量的 GET 抽查响应，必要时请求小范围字节。
   HEAD 失败不能单独判定不可播。HLS 用 GET 检查 2xx 和正文开头 #EXTM3U，实际解码需 App 验证。
⑤ 脚本若实现 subtitles 阶段（manifest capabilities 含 "subtitles"）：
   subtitles({ ...章节简单字段, bookId, chapterId }) → 返回 [{start,end,text}]（毫秒、相对本章开头），
   校验每条都含 text 且 start 是数字；返回 [] 或 null 也算通过（本集无字幕）。
   只实现前三阶段的脚本跳过此步。
⑥ 若有推荐位，按外置配置优先、槽位继承默认脚本的规则加载，调用 entry({groupId,page,limit})，
   校验搜索结果格式，再用主源打开章节。区分合法空页、无测试数据、未实测及契约错误。

【第三步：定位与修复】
- 最常见的病根是"响应字段名对不上"：把测试桩里 log 出来的真实响应 JSON 与脚本的
  解析逻辑逐一对照，修改字段候选/兜底链去适配真实字段；保持宽兜底，不要删其他分支
- 签名/加密对不上时，核对拼接顺序、时间戳单位（秒/毫秒）、JSON 是否紧凑格式
- 只改与失败相关的逻辑；每处修改先用一句话说明原因再动手

【最终输出】
1. 结论：通过 / 未通过，附各阶段实测数据（命中 X 本、Y 章、直链 HTTP 状态）
2. 问题清单：每条 = 现象 → 原因 → 改动
3. 修复后的完整脚本（不要省略任何行）；若改了 manifest.json 也一并给出
4. 提醒我：改完要重新打包再导入——直接用下方「AI 一键打包 .jdr」提示词，或
   python scripts/pack_jdr.py 源目录 输出.jdr

========== manifest.json、源脚本及配置 ==========
（粘贴在这里）

========== 测试关键词 ==========
（例如：三体）
```

</details>

## 📦 AI 一键打包 .jdr

最后一步——不会压 zip、懒得装 Python？把下面的提示词给 AI：**能执行代码的 AI**（ChatGPT 代码  
解释器 / Claude Code / ZCode 等）会直接产出可下载的 `.jdr` 文件；**纯聊天 AI** 打不出二进制包  
（ZIP 含 CRC32 校验和，凭空生成必然损坏，提示词里已明令禁止它硬造），会退而求其次——给你  
打包好的全部文件 + 一条你系统专属的一键命令（Windows 双击即用的 .bat / macOS 一行 zip 命令，  
均为系统自带、零安装），运行一下就得到 `.jdr`。

至此闭环齐了：🤖 [编写](#-ai-一键编写接口源) → 🧪 [验证](#-ai-一键验证接口源) → 📦 打包 → [导入](#三步上手)。

<details>
<summary><b>点开复制完整提示词</b></summary>

```text
你是 Timbre 播放器「接口源」打包助手。请把我提供的接口源（manifest.json + 脚本文件）
打包成一个可直接导入播放器的 .jdr 文件；如果我只给了接口信息而没有文件，你先按
规范补齐文件再打包。

【.jdr 是什么】
本质是 ZIP 改了后缀。包内根层必须直接是 manifest.json 和脚本文件——不能多套一层
目录，否则导入时报"包内缺少 manifest.json"。

【路线 A：你能执行代码或能产出文件】（ChatGPT 代码解释器 / Claude Code / ZCode 等）
1. 建干净目录，按相对路径写入 manifest.json、主脚本、外置推荐配置和实际使用的推荐脚本。
   不要放入旧包、测试或文档。最多 64 个条目，单文件 5 MiB，解压 32 MiB，压缩包 20 MiB。
2. 优先用 python scripts/pack_jdr.py 源目录 输出.jdr。没有工具时只压缩上述清单中的文件。
3. 把生成的 .jdr 交给我下载，或写到我能取到的路径
4. 打包后自检：重新打开 zip，确认根层就是 manifest.json + 全部脚本（没有多套目录）、
   manifest.json 能正常 JSON 解析、每个 sources[].script 在包内都存在

【路线 B：你只能输出文本】（没有执行环境的聊天 AI）
你打不出二进制 zip（ZIP 含 CRC32 校验和与字节偏移，凭空生成必然损坏）——不要尝试
直接输出 .jdr 或它的 base64。改为给我两样东西：
1. 完整的 manifest.json 和每个脚本文件，逐个标注保存文件名
2. 针对我操作系统的"一键打包"产物（我只想要对应我系统的那一种）：
   - Windows：一个双击即可运行的 .bat（用 PowerShell 的 Compress-Archive 把该目录里的
     manifest.json 和脚本压成 zip——它会强制 .zip 后缀，压完重命名为 .jdr），或一条
     可直接粘贴进 PowerShell 窗口的等价命令
   - macOS / Linux：一行终端命令，例如 cd 进目录后 zip -X ../包名.jdr manifest.json demo.js demo_rank.json demo_rank.js
     （系统自带 zip）
   并说明清楚：各文件分别存成什么名字、放进哪个文件夹、在哪运行、运行后去哪拿 .jdr

【打包校验规则（两条路线都必须执行）】
- 包 id：小写字母/数字开头，仅含 a-z 0-9 . _ -，2-64 位
- 源 id：全局唯一，且必须与脚本里 registerSource({ id }) 完全一致（打包前打开脚本核对）
- capabilities 只允许 search、chapters、audio、login、subtitles、chapterPaging。更新时建议递增版本。
- 多个源可合一包：sources 数组多项，每个 script 文件都要放进包里
- 仅当源站证书链损坏时加 "allowInsecure": true，其余字段保持默认

【我提供的内容】
（粘贴 manifest.json 和各脚本文件；或描述源站接口信息让我先生成再打包；
并注明你的操作系统：Windows / macOS / Linux）
```

</details>

---

这里是播放器「接口源」功能的示例与开发文档目录。一个**接口源** = 一个 `.jdr` 文件  
（本质是 ZIP），里面装着一份 `manifest.json`（接口信息）+ 一个或多个 `.js` 脚本  
（实现 搜索 / 获取章节 / 音频直链 三个阶段）。脚本由播放器内置的 QuickJS 沙箱在  
**设备本地**执行，请求直接发往各接口自己的服务器，与播放器内置的任何在线服务无关。

## 目录导航

| 文件                                                            | 说明                                                                  |
| ------------------------------------------------------------- | ------------------------------------------------------------------- |
| [extension-dev-guide.md](extension-dev-guide.md)              | **接口源开发指南**（主文档）：如何编写接口（含 Python→JS 对照、加密桥用法、防盗链头）、如何打包 .jdr、如何导入验证、常见坑 |
| [abts-bili/](abts-bili/)                                      | **完整真实示例**：B站有声源（Cookie 风控预热 + Wbi 签名 + 防盗链 `{url, headers}`）——Web API 类站点的参考模板 |
| [\_template.js](_template.js)                                 | **空白脚本模板**：复制它开始写你自己的接口，注释里有 manifest.json 的完整字段说明                  |
| [\_template-rank.js](_template-rank.js)                       | **推荐脚本模板**：发现页推荐位怎么写（独立脚本 + 独立 JSON 配置 + 缓存），不注册源                 |
| [demo-source/](demo-source/)                                  | **最小示例包**：三阶段源 + 独立推荐配置（manifest.json / demo.js / demo_rank.json / demo_rank.js）   |
| [章节分页](chapter-paging.md) · [分页模板](paged-source/) | 批量、单首及游标续取 |
| [接口字段契约](source-contract.md) · [沙箱 API](sandbox-api.md) | 入参、返回值、字段别名、宿主全局函数 |
| [音乐](music-source/) · [推荐流](stream-source/) · [直播](live-source/) · [歌词](lyrics-source/) · [多源](multi-source/) | 离线契约示例 |
| [QQ 音乐](qqmusic/) · [喜马拉雅](ximalaya/) | 平台参考。QQ 音乐普通包是 0.1.0，0.2.0 的 single 为逐首，windowed 为批量。同包 ID 选一安装 |
| [兼容矩阵](compatibility.md) · [问题排查](troubleshooting.md) | 能力声明和常见错误 |
| [包配置模板](_template-manifest.json) · [推荐配置模板](_template-rank.json) · [Schema](schemas/) | 编辑器补全和类型检查 |
| [静态校验](../scripts/validate_jdr.py) · [离线测试](../scripts/test_source.cjs) | 检查目录或包，模拟 JS 调用 |
| [Python 打包](../scripts/pack_jdr.py) · [Kotlin 入口](../scripts/pack_jdr.main.kts) | 共用 Python 3.9+ 校验和打包逻辑，后者另需 Kotlin 运行器 |

## 三步上手

1. **写接口**：复制 `_template.js`（或直接以 [abts-bili/](abts-bili/) 为模板），实现  
   `search / chapters / audio` 三个 `async` 函数。  
   标准字段与三阶段的入参出参，见 [开发指南 · 契约对照](extension-dev-guide.md#一契约对照python-parseparams--js-registersource)。
2. **配 manifest**：包 id 与源 id 的规则、多接口合一的写法，  
   见 [开发指南 · 打包](extension-dev-guide.md#四打包成-jdr) 与 [demo-source/manifest.json](demo-source/manifest.json)。
   **（可选）加发现页推荐位**。推荐脚本不注册源，只挂全局函数，配置放独立 JSON，
   源里只加一行 `"recommenderConfig": "xxx.json"`。模板见 [\_template-rank.js](_template-rank.js)，  
   可运行示例见 [demo-source/demo_rank.json](demo-source/demo_rank.json)（`hot` 缓存 3 小时、`newest` 不缓存）。
3. **打包导入**。执行 `python scripts/pack_jdr.py 你的目录 输出.jdr`，然后进入
   播放器 **设置 → 接口源 → 导入 .jdr 文件 / 从链接导入**。

复制模板到 samples 的子目录时，将两份 JSON 分别命名为 `manifest.json`、`yourrank.json`，将两个 JS 文件命名为 `yoursource.js`、`yourrank.js`。把 `$schema` 的 `./schemas/` 改为 `../schemas/` 或移除该字段。无需推荐时删除 `recommenderConfig` 和两份推荐文件。demo-source 的 API 为示意地址。

发布开发套件前检查 `git status --short -uall -- samples scripts`。确认文档、Schema、模板、示例源码和测试工具均已纳入交付范围。逐一核对平台示例的分发范围，未随包提供时同步调整导航。不要把本地旧包混入新包。

## 音频返回的三种形态（重要）

| 写法 | 用途 |
| --- | --- |
| `return 'https://...mp3'` | 普通CDN:无特殊请求头 |
| `return { url: 'https://...' }` | 等价于上一种 |
| `return { url: '...', headers: { Referer: '...' } }` | **防盗链CDN**(B站等):拉流时播放器自动带上头 |

遇到"搜索正常但播放 403"的站点，就是最后一种：参考 [abts-bili/abts.js](abts-bili/abts.js) 的  
audio 阶段，把站点要求的 Referer/UA/Cookie 放进 `headers` 一起返回，其余交给播放器。  
完整说明见 [开发指南 · 示例源C](extension-dev-guide.md#三五示例源-cb站有声web-api--wbi-签名--防盗链-referer-头)。

## 推荐位（发现页）

发现页的推荐位 = **独立推荐脚本** + **独立 JSON 配置**，主 manifest 只留一行引用，
不会随着推荐位变多而膨胀：

```json
// manifest.json（源里只加这一行）
{ "sources": [{ "id": "mysource", "script": "yoursource.js",
                "recommenderConfig": "myrank.json" }] }
```

```json
// myrank.json
{
  "script": "myrank.js",
  "recommenders": [
    { "id": "hot", "name": "热门榜单", "entry": "__rec_hot",
      "description": "站内播放量最高", "cacheMinutes": 180, "pageSize": 16 }
  ]
}
```

```js
// myrank.js —— 不调用 registerSource，只挂全局函数
globalThis.__rec_hot = async function (params) {
  var resp = await http.get('https://api.example.com/rank', { timeoutMs: 15000 });
  return (JSON.parse(resp.body).list || []).map(function (it) {
    return { id: String(it.id), bookTitle: it.title, albumId: String(it.id) };
  });
};
```

要点：

- `script` 在 JSON 顶部写一次，所有槽位继承；某个槽位要用别的脚本时单独写 `script` 覆盖
- `entry` 是脚本里挂到 `globalThis` 的函数名，宿主调用时 `params = { groupId, page, limit }`
- 返回值与 `search` 阶段**完全一致**；点击后走**主源**的 `chapters/audio`，
  自定义字段（如 `albumId`）照常透传
- `cacheMinutes` 按槽位配置：`180` = 3 小时内再点直接用缓存、不发任何请求；
  `0` 或不写 = 该推荐位不缓存，每次实时拉取
- `pageSize`（可选）：该榜单**每页实际条数**。宿主默认按 30 条请求，服务端固定页大小小于 30 的源
  （例如番茄榜单每页 16 条）必须写，否则第一页就会被判定为最后一页。
  - 必须等于真实条数：写大了会第一页就停，写小了会把一页拆成两页且 `offset` 错位；
  - `-1` 表示页大小不确定，宿主翻到空页/整页重复为止（最多 200 页），但它**不修 `offset`**，
    页大小固定但未知时仍应抓包确认后写死；
  - `0` 或不写 = 沿用 30。
- 老的写法 `"recommenders": [...]` 直接内联在 manifest 里仍可用，两种二选一

完整可运行示例见 [demo-source/](demo-source/)：`demo_rank.json` 里 `hot` 配了 3 小时缓存、
`newest` 不缓存，`demo_rank.js` 一个脚本挂了两个推荐函数。

## 沙箱能力速览

脚本里可以直接用的全局函数（完整说明见指南）：

- 网络：`http.get(url, opts)` / `http.post(url, opts)` → `{status, headers, body}`
- 摘要：**`md5Hex`&#x20;**`sha256Hex` `hmacSha256Hex`
- 编码：`base64Encode/Decode/ToUtf8` `hexToBytes` `bytesToHex` `utf8ToBytes` `bytesToUtf8`
- 加密：`aesEcbEncryptB64/Decrypt` `aesCbcEncrypt/Decrypt`（第三参为 IV）
  `aesGcmEncrypt/Decrypt` `chacha20Poly1305Encrypt/Decrypt`（12 字节 nonce = ChaCha20，24 字节 = XChaCha20）
  `sm4EcbEncrypt/Decrypt` · `rsaEncrypt(data, modulusHex, exponentHex)`（无填充，输出模数同长）
- 杂项：`randomBytes` `timestamp` `timestampMs` `urlEncode/Decode` `log` `sleep(ms)`（0–5000，限速/延时用）
- 抓取：`htmlSelect(html, {list, fields, base})` `htmlText(html)` —— 没有 JSON 接口的站点用它
- 账号：`cookies(url)` `getPref(key)` `setPref(key, value)`（**同步**，旧主机上没有，调用前 `typeof` 判断）

## 登录（需要账号才能听付费/会员内容时）

在 `registerSource` 里加三个字段 + 一个 `checkLogin()`，manifest 的 `capabilities` 里写 `"login"`，
插件页那一行就会出现「登录」按钮：

```js
registerSource({
  id: 'mysource',
  loginUrl: 'https://example.com/login',        // App 内 WebView 打开的真实登录页
  loginDesktop: false,                           // 页面需要桌面 UA 时设 true
  loginAltUrl: 'https://example.com/login?web',  // 可选：备用（电脑版）登录页

  async checkLogin() {
    const resp = await http.get('https://example.com/api/me', { timeoutMs: 15000 });
    const me = resp.status === 200 ? JSON.parse(resp.body) : null;
    if (!me || !me.nickname) throw new Error('还没有登录');
    return me.nickname;   // 返回昵称 ⇒ 插件页显示「已登录 xxx」
  },
})
```

登录成功后宿主把 WebView 的 Cookie 按 **源 id 隔离**存进 Cookie 罐，之后该源的
`http.get/post` 自动带上（脚本显式写的 `Cookie` 头优先）。需要手动取 Cookie 用
`cookies(url)`；需要存续期 token 用 `getPref/setPref`。

`loginAltUrl` 存在时登录页会多一个「电脑版 / 手机版」切换，用来对付「不下载 App 不让登录」的站点。

完整契约、Cookie 匹配规则、AES 密钥编码等坑，见
[开发指南 · 登录](extension-dev-guide.md#三八登录账号态与-cookie-共享)。模板见
[\_template.js](_template.js) 的登录示例需要替换 URL。无需登录时删除登录相关代码和 `login` 能力。

## 注意事项

- 源 id（`sources[].id`）**全局唯一**且须与脚本里 `registerSource({ id })` 一致；  
  同一源 id 不能同时存在于两个已导入的包。
- 包 id（`manifest.id`）可以随意改（小写字母/数字/`._-`），同名包重复导入 = 更新。
- 两个源可以封装进**同一个 .jdr**（`sources` 数组多项、多个脚本文件），参考指南打包一节。
- 源站证书链损坏时，在 manifest 里加 `"allowInsecure": true`（只影响该包）。
- 用 `scripts/pack_jdr.py` 打包会做静态校验：主脚本是否存在、`registerSource` 的 id 是否与
  manifest 一致、`recommenderConfig` 是否进包、推荐位的 `entry`/`cacheMinutes` 是否合法，
  只打包清单及实际引用的文件。无法静态识别动态注册时会提示，仍需在 App 里验证。
