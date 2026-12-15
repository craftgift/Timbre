// ============================================================
// Timbre 接口源开发模板（.jdr 扩展包）
// ------------------------------------------------------------
// 一个 .jdr 包 = ZIP 文件（后缀 .jdr），内含：
//   manifest.json     包描述 + 源声明（见下方注释）
//   yoursource.js     源脚本（可多个）
//   yourrank.json     可选：推荐位独立配置（推荐，见 _template-rank.js）
//   yourrank.js       可选：推荐脚本（不注册源，只挂全局函数）
//
// manifest.json 示例（复制时去掉注释，无推荐位时删除 recommenderConfig 和前一行末尾逗号）：
// {
//   "id": "com.example.mysource",          // 全局唯一，小写字母/数字/._-
//   "name": "我的接口源",                   // 显示名
//   "version": "1.0.0",                     // 更新时必须递增
//   "author": "you",
//   "description": "一句话描述",
//   "homepage": "https://...",
//   "allowInsecure": false,                 // true = 允许该包的 http 桥信任坏证书
//   "sources": [{
//     "id": "mysource",                     // 全局唯一的源 id（路由键 jdr:mysource）
//     "name": "我的源",                     // 搜索页 chip 上显示的名字
//     "script": "yoursource.js",            // 包内脚本路径
//     "capabilities": ["search", "chapters", "audio", "login"],
//     // ↑ 写了 "login"，插件页那一行才会出现「登录」按钮。
//     //   脚本没提供 loginUrl + checkLogin 时不要写，否则按钮会打开一个空页面。
//     //   写了 "subtitles" 并实现 subtitles() 阶段，播放页才会出现左滑字幕入口。
//     "description": "发现页上显示的源简介（可选）",
//     // 推荐位（可选）：指向独立配置，总 manifest 只留这一行；
//     // 也可以直接内联 "recommenders": [...], 两种写法二选一。
//     "recommenderConfig": "yourrank.json"
//   }]
// }
//
// 脚本约定：自注册 IIFE，调用 registerSource()，三个 async 阶段函数。
// 标准字段（完整别名见 extension-dev-guide.md）：
//   search   → [{ id, bookTitle, bookImage?, bookAnchor?, bookDesc?, count?, ...自定义 }]
//              bookImage / bookAnchor 用于整本书或歌单。
//   chapters → [{ chapter_id, title, order?, duration?, artist?, cover?, ...自定义 }]
//              duration 单位秒，artist（别名 anchor）为歌手或演播者，cover 为单曲封面。
//              本模板返回完整列表，宿主传 page=1、size=0，一次返回全部章节。
//              如改用分页，须改写 chapters，在源的 capabilities 添加 "chapterPaging"，可同级配置
//              "chapterPagingOptions": {"pageSize": 1, "prefetchDistance": 0}。
//              此时返回 {items:[...], nextCursor:"下一批游标", isStream:false}，
//              首批 page=1 无 cursor，后续传回上批 nextCursor。items 数量不超过 params.size。
//              nextCursor 用字符串，null 表示结束。请求失败应抛错。推荐流可用 isStream: true。
//              pageSize 1–100，prefetchDistance 0–100。1/0 逐首续取，默认 30/5 批量预取。
//              重启后游标丢失，有限列表请提供稳定 ID 和全局递增的 order。
//              完整可运行的通用分页模板见 paged-source/，契约见 chapter-paging.md。
//              完整列表模式下如需循环拉取多页，用 await sleep(ms)（0–5000ms）降速，
//              空页先重试几次再判定到底（写法见开发指南「三·十、分页限流」）。
//   audio    → "https://....mp3" / { url: "..." } / { url, headers }
//              url 路径以 .m3u8 结尾时按 HLS 播放，headers 会同时带到
//              清单、分片和密钥请求（见开发指南「三·七、HLS 播放列表」）。
// 透传仅合并顶层 JSON 基本值，忽略对象和数组。宿主基础参数优先，分页 cursor 由宿主管理。
// 附加字段在重启或缓存淘汰后可能丢失（章节缓存 200 条），请用稳定 ID 恢复必要信息。
// 章节缓存无 order 时，宿主会在有正数集号时为 audio 补上 order。
//   params: search   = { keyword, page, limit }
//           chapters = { bookId, page, size, cursor?, ...search自定义字段 }
//           audio    = { bookId, chapterId, order?, ...chapters自定义字段 }
//           subtitles = { bookId, chapterId, ...chapters自定义字段 }
//
// 推荐位（发现页，可选）：
//   推荐脚本是**独立文件**，不调用 registerSource()，只把一个 async 函数挂到
//   globalThis，函数名与 yourrank.json 里的 entry 一致：
//       globalThis.__rec_hot = async (params) => [ ...与 search 相同字段... ]
//   宿主调用时 params = { groupId, page, limit }；失败直接 throw。
//   yourrank.json 里每个推荐位可写 "cacheMinutes": 180（范围 0–10080）—— 有效期内再次点开
//   直接用缓存、不发请求（0 或不写 = 该推荐位不缓存）。
//   完整模板见 _template-rank.js。
//
// 两个打包入口均需 Python 3.9+，按 manifest 引用收集文件。ZIP 最多 64 个条目，
// 包体最多 20 MiB，解压后每个文件最多 5 MiB，合计最多 32 MiB。
// 出错直接 throw new Error('原因')，会显示在界面上。
//
// 登录（可选，需要账号才能听付费/会员内容时用）：
//   在 registerSource({...}) 里声明三个字段即可，.jdr 格式不变：
//     loginUrl      手机版登录页（App 内 WebView 打开的真实站点页面）
//     loginDesktop  true = 该页面本身要桌面 UA 才能正常渲染（如扫码登录页）
//     loginAltUrl   备用登录页，通常是电脑版；手机版被「打开 App」横幅挡住时
//                   用户可一键切换（登录页右上角会出现「电脑版/手机版」）
//   并实现 checkLogin()：
//     - 已登录：return 昵称字符串，或 return true
//     - 未登录：throw new Error('还没有登录 xxx')
//   登录成功后，App 会把 WebView 的 Cookie 写进这个源专属的 Cookie 罐，
//   之后 http.get/post 自动带上（脚本里显式写的 Cookie 头优先）。
//
//   脚本里可用的账号相关全局函数（老主机上没有，调用要 typeof 判断）：
//     cookies(url)        该源 Cookie 罐里匹配 url 的 Cookie 头，没有返回 ''
//     getPref(key)        读取该源的持久化设置，未设置返回 null
//     setPref(key, value) 写入设置，value 传 null 表示删除
//   ⚠ 它们都是**同步**的，不要 await。
// ============================================================
;(function () {
  'use strict';

  var HOST = 'https://api.example.com';

  registerSource({
    id: 'mysource', // 必须与 manifest.sources[].id 一致

    // ---------- 登录（可选，不需要就整段删掉） ----------
    // 声明后插件页出现「登录」，点开在 App 内打开这个真实站点页面。
    loginUrl: 'https://example.com/login',
    loginDesktop: false, // 页面需要桌面 UA 时设 true
    loginAltUrl: 'https://example.com/login?from=web', // 可选：电脑版备用页

    // 用户点「完成登录」后调用：拿到昵称说明成功，抛错说明还没登录。
    async checkLogin() {
      // Cookie 已由宿主注入，这里直接请求「当前用户」接口即可。
      var resp = await http.get(HOST + '/me', { timeoutMs: 15000 });
      if (resp.status !== 200) throw new Error('还没有登录（HTTP ' + resp.status + '）');
      var me = JSON.parse(resp.body);
      if (!me || !me.nickname) throw new Error('还没有登录');
      return me.nickname; // 返回昵称，源那一行会显示「已登录 xxx」
    },

    // ---------- 搜索 ----------
    async search(params) {
      // params = { keyword, page, limit }
      var resp = await http.get(HOST + '/search', {
        params: { key: params.keyword, page: params.page, limit: params.limit },
        headers: { 'User-Agent': 'MySource/1.0' },
        timeoutMs: 15000,
      });
      if (resp.status !== 200) throw new Error('搜索失败: HTTP ' + resp.status);
      var data = JSON.parse(resp.body);
      return (data.list || []).map(function (item) {
        return {
          // 本例用专辑 ID 作稳定 bookId，确保重启后可直接查询。
          id: String(item.album_id || item.id),
          bookTitle: item.title,
          bookImage: item.cover || '',
          bookAnchor: item.author || '',
          bookDesc: item.intro || '',
          count: item.tracks || 0,
          // 缓存命中时可在 chapters 中取得
          albumId: String(item.album_id || ''),
        };
      });
    },

    // ---------- 章节 ----------
    async chapters(params) {
      // params = { bookId, page: 1, size: 0, albumId? }
      var albumId = String(params.albumId || params.bookId);
      var resp = await http.get(HOST + '/chapters/' + albumId, { timeoutMs: 20000 });
      if (resp.status !== 200) throw new Error('章节获取失败: HTTP ' + resp.status);
      var data = JSON.parse(resp.body);
      return (data.chapters || []).map(function (item, idx) {
        return {
          chapter_id: String(item.id),
          title: item.title,
          order: item.index || idx + 1,
          duration: item.duration || 0,
          artist: item.artist || item.anchor || '',
          cover: item.cover || '',
          // 缓存命中时可在 audio 和 subtitles 中取得
          albumId: albumId,
        };
      });
    },

    // ---------- 音频直链 ----------
    async audio(params) {
      // params = { bookId, chapterId, albumId?, order? }
      var resp = await http.post(HOST + '/play', {
        json: { albumId: params.albumId || params.bookId, chapterId: params.chapterId },
        timeoutMs: 30000,
      });
      if (resp.status !== 200) throw new Error('音频获取失败: HTTP ' + resp.status);
      var data = JSON.parse(resp.body);
      if (data && data.url) return String(data.url);
      throw new Error('未找到音频URL');
    },

    // ---------- 字幕（可选）：manifest 声明 "subtitles" 能力后生效 ----------
    // 返回 [{ start, end, text }]，时间毫秒、相对本章开头；end 可省略。
    // 本章没有字幕返回 [] 或 null，界面显示「本集暂无字幕」。
    async subtitles(params) {
      // params = { bookId, chapterId, ...chapters透传字段 }
      var resp = await http.get(HOST + '/transcript/' + params.chapterId, { timeoutMs: 15000 });
      if (resp.status !== 200) throw new Error('字幕获取失败: HTTP ' + resp.status);
      var data = JSON.parse(resp.body);
      return (data.cues || []).map(function (cue) {
        return { start: cue.begin, end: cue.finish, text: cue.line };
      });
    },
  });
})();
