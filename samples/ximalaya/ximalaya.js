// 喜马拉雅接口源：搜索 / 章节 / 音频 / 登录。
// 接口均为实机验证过的公开接口：
//   - 搜索：search.ximalaya.com/front/v1（匿名可用）；登录后优先用网页版 revision 搜索
//   - 章节：mobile.ximalaya.com/mobile/others/ca/album/track/{albumId}/true/{page}/{size}
//   - 音频：mobile-playpage baseInfo（密文需 AES-ECB 解密），失败时回落到章节里的 playUrl64
//   - 登录：m.ximalaya.com/login，用 revision/main/getCurrentUser 校验
;(function () {
  'use strict';

  var WEB_UA =
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'Chrome/126.0.0.0 Safari/537.36';
  var TING_UA = 'ting_9.0.75';
  var PLAY_KEY_HEX = 'aaad3e4fd540b0f79dca95606e72bf93';

  var WEB = 'https://www.ximalaya.com';
  var MOBILE = 'https://mobile.ximalaya.com';
  var SEARCH_HOST = 'https://search.ximalaya.com';

  var WEB_HEADERS = {
    'User-Agent': WEB_UA,
    Referer: 'https://www.ximalaya.com/',
    Accept: 'application/json',
  };

  function httpsify(url) {
    var s = String(url || '').trim();
    if (!s) return '';
    if (s.indexOf('//') === 0) return 'https:' + s;
    if (s.indexOf('http://') === 0) return 'https://' + s.substring(7);
    // 少数专辑的 playPath 只给裸域名/路径（aod.cos.tx.xmcdn.com/storages/...），补协议头
    if (/^[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+(:\d+)?\//.test(s)) return 'https://' + s;
    return s;
  }

  function isHttpUrl(url) {
    return /^https?:\/\/[^\s]+/i.test(String(url || ''));
  }

  function parseJson(text) {
    try {
      return JSON.parse(text);
    } catch (e) {
      return null;
    }
  }

  // 宿主会把登录 WebView 的 Cookie 共享给同域请求；这里只用来判断是否已登录。
  function loginCookie() {
    try {
      if (typeof cookies !== 'function') return '';
      var c = cookies('https://www.ximalaya.com/');
      if (typeof c === 'string') return c;
      if (c && typeof c === 'object') {
        var parts = [];
        for (var k in c) {
          if (Object.prototype.hasOwnProperty.call(c, k)) parts.push(k + '=' + c[k]);
        }
        return parts.join('; ');
      }
    } catch (e) {
      // 老宿主没有 cookies()，按未登录处理
    }
    return '';
  }

  function loggedIn() {
    var c = loginCookie();
    return c.indexOf('1&_token') >= 0 || c.indexOf('1%26_token') >= 0 || c.indexOf('1&_device') >= 0;
  }

  function toBook(it, opts) {
    var o = opts || {};
    var id = String(it.albumId || it.id || '');
    if (!id) return null;
    var title = it.albumTitle || it.title || '';
    if (!title) return null;
    return {
      id: id,
      bookTitle: title,
      bookImage: httpsify(it.albumCoverPath || it.coverPath || it.cover_path || it.cover || ''),
      bookAnchor: it.albumUserNickName || it.anchorName || it.nickname || '',
      bookDesc: it.intro || it.custom_title || '',
      count: Number(it.albumTrackCount || it.trackCount || it.tracks || 0),
      // 透传给 chapters
      albumId: id,
      vip: !!it.isPaid,
      source: o.source || '',
    };
  }

  // ---------------- 搜索 ----------------

  async function searchAndroid(keyword, page, limit) {
    var resp = await http.get(SEARCH_HOST + '/front/v1', {
      params: {
        core: 'album',
        kw: keyword,
        page: page,
        rows: limit,
        spellchecker: 'true',
        condition: 'relation',
        device: 'android',
        version: '9.0.75',
        paidFilter: 'false',
      },
      headers: { 'User-Agent': TING_UA, Accept: 'application/json' },
      timeoutMs: 20000,
    });
    if (resp.status !== 200) throw new Error('搜索失败: HTTP ' + resp.status);
    var data = parseJson(resp.body);
    var docs = (data && data.response && data.response.docs) || [];
    var out = [];
    for (var i = 0; i < docs.length; i++) {
      var book = toBook(docs[i]);
      if (book) out.push(book);
    }
    return out;
  }

  async function searchWeb(keyword, page, limit) {
    var resp = await http.get(WEB + '/revision/search/main', {
      params: {
        core: 'album',
        kw: keyword,
        page: page,
        rows: limit,
        spellchecker: 'true',
        condition: 'relation',
        device: 'web',
      },
      headers: WEB_HEADERS,
      timeoutMs: 20000,
    });
    if (resp.status !== 200) throw new Error('搜索失败: HTTP ' + resp.status);
    var data = parseJson(resp.body);
    var docs = (data && data.data && data.data.album && data.data.album.docs) || [];
    var out = [];
    for (var i = 0; i < docs.length; i++) {
      var book = toBook(docs[i]);
      if (book) out.push(book);
    }
    return out;
  }

  async function search(params) {
    var p = params || {};
    var keyword = String(p.keyword || '').trim();
    if (!keyword) return [];
    var page = Math.max(1, Number(p.page || 1));
    var limit = Math.max(1, Math.min(50, Number(p.limit || 30)));

    // 网页版搜索要账号态，未登录时会返回风控，直接走手机版搜索。
    if (loggedIn()) {
      try {
        var web = await searchWeb(keyword, page, limit);
        if (web.length) return web;
      } catch (e) {
        log('ximalaya web search failed: ' + e);
      }
    }

    var list = await searchAndroid(keyword, page, limit);
    // 长关键词偶发空结果，退化到首段关键词再试一次。
    if (!list.length && keyword.indexOf(' ') > 0) {
      list = await searchAndroid(keyword.split(' ')[0], page, limit);
    }
    if (list.length && !loggedIn()) log('ximalaya search: 登录后可用会员与已购内容');
    return list;
  }

  // ---------------- 章节 ----------------

  function pushTrack(out, track, albumId) {
    var id = String(track.trackId || track.id || '');
    var title = track.title || '';
    if (!id || !title) return;
    out.push({
      chapter_id: id,
      title: title,
      order: out.length + 1,
      duration: Number(track.duration || 0),
      albumId: albumId,
      // 章节接口本身带直链，作为音频阶段的兜底
      direct: httpsify(track.playUrl64 || track.playPathAacv164 || track.playUrl32 || ''),
      isPaid: !!track.isPaid,
    });
  }

  async function chaptersFromCa(albumId) {
    var pageSize = 200;
    var out = [];
    var total = 0;
    var effective = 0;
    for (var page = 1; page <= 200; page++) {
      var resp = await http.get(MOBILE + '/mobile/others/ca/album/track/' + albumId + '/true/' + page + '/' + pageSize, {
        headers: { 'User-Agent': TING_UA, Accept: 'application/json' },
        timeoutMs: 20000,
      });
      if (resp.status !== 200) throw new Error('章节请求失败: HTTP ' + resp.status);
      var data = parseJson(resp.body);
      if (!data || Number(data.ret) !== 0) throw new Error('章节接口返回异常: ' + (data && data.msg ? data.msg : 'ret=' + (data && data.ret)));
      var tracks = data.tracks || {};
      var list = tracks.list || [];
      if (!list.length) break;
      if (!effective) effective = list.length;
      if (!total) total = Number(tracks.totalCount || 0);
      for (var i = 0; i < list.length; i++) pushTrack(out, list[i], albumId);

      var maxPage = Number(tracks.maxPageId || 0) || (total ? Math.ceil(total / effective) : 0);
      if (maxPage && page >= maxPage) break;
      if (!maxPage && list.length < pageSize) break;
      await sleep(200);
    }
    return out;
  }

  async function chaptersFromLegacy(albumId) {
    var out = [];
    for (var page = 1; page <= 200; page++) {
      var resp = await http.get(MOBILE + '/mobile/v1/album/track', {
        params: { albumId: albumId, pageId: page, pageSize: 200, isAsc: true, device: 'android' },
        headers: { 'User-Agent': TING_UA, Accept: 'application/json' },
        timeoutMs: 20000,
      });
      if (resp.status !== 200) break;
      var data = parseJson(resp.body);
      var list = (data && data.list) || [];
      if (!list.length) break;
      for (var i = 0; i < list.length; i++) pushTrack(out, list[i], albumId);
      if (list.length < 200) break;
      if (data.maxPageId && page >= Number(data.maxPageId)) break;
      await sleep(200);
    }
    return out;
  }

  async function chapters(params) {
    var p = params || {};
    var albumId = String(p.albumId || p.bookId || '');
    if (!albumId) throw new Error('缺少专辑 ID');
    var out = [];
    try {
      out = await chaptersFromCa(albumId);
    } catch (e) {
      log('ximalaya ca chapters failed: ' + e);
    }
    if (!out.length) out = await chaptersFromLegacy(albumId);
    if (!out.length) throw new Error('没有取到章节，专辑可能已下架或需要登录');
    return out;
  }

  // ---------------- 音频 ----------------

  function playUrlCandidates(list) {
    if (!list || !list.length) return [];
    var out = [];
    var seen = {};
    function push(item) {
      if (!item || !item.url) return;
      var u = decryptPlayUrl(item.url);
      if (u && !seen[u]) {
        seen[u] = 1;
        out.push(u);
      }
    }
    var prefer = ['M4A_64', 'MP3_64', 'M4A_24', 'MP3_32'];
    for (var i = 0; i < prefer.length; i++) {
      for (var j = 0; j < list.length; j++) {
        if (String(list[j].type || '').toUpperCase() === prefer[i]) push(list[j]);
      }
    }
    for (var k = 0; k < list.length; k++) push(list[k]);
    return out;
  }

  // aesEcbDecrypt 返回的是字节数组（Uint8Array），必须解码成字符串再用。
  function bytesToString(v) {
    if (v === null || v === undefined) return '';
    if (typeof v === 'string') return v;
    if (typeof bytesToUtf8 === 'function') {
      try {
        return String(bytesToUtf8(v));
      } catch (e) {
        // 落到下面的逐字节解码
      }
    }
    if (typeof v.length === 'number') {
      var out = '';
      for (var i = 0; i < v.length; i++) out += String.fromCharCode(v[i] & 0xff);
      return out;
    }
    return String(v);
  }

  // baseInfo 返回的 url 可能是 AES-ECB 密文；明文 http(s) 直接放行。
  // 解出来不是合法 URL 时按失败处理，避免把乱码当成地址交给播放器。
  function decryptPlayUrl(raw) {
    var s = String(raw || '').trim();
    if (!s) return '';
    if (isHttpUrl(s)) return httpsify(s);
    try {
      if (typeof aesEcbDecrypt === 'function' && typeof hexToBytes === 'function') {
        var plain = httpsify(bytesToString(aesEcbDecrypt(s, hexToBytes(PLAY_KEY_HEX))).trim());
        if (isHttpUrl(plain)) return plain;
        log('ximalaya decrypt result is not a url: ' + plain.slice(0, 80));
      }
    } catch (e) {
      log('ximalaya decrypt failed: ' + e);
    }
    return '';
  }

  function firstHttpUrl() {
    for (var i = 0; i < arguments.length; i++) {
      var s = httpsify(arguments[i]);
      if (isHttpUrl(s)) return s;
    }
    return '';
  }

  function directOf(track) {
    return firstHttpUrl(
      track.playUrl64,
      track.playPathAacv164,
      track.playPathAacv224,
      track.playUrl32
    );
  }

  // 音频 CDN 对没有 App UA 的请求直接 403（实测：curl 默认 UA 403，ting_9.0.75 206）。
  function stream(url) {
    return { url: url, headers: { 'User-Agent': TING_UA } };
  }

  // 宿主的章节附加字段是进程内 LRU（200 条），audio 阶段常常只剩
  // bookId/chapterId/order，直链透传会丢。这里按 trackId 自己回专辑里翻。
  var albumPages = {};

  async function albumPage(albumId, page, pageSize) {
    var key = albumId + '/' + page + '/' + pageSize;
    if (albumPages[key]) return albumPages[key];
    var resp = await http.get(
      MOBILE + '/mobile/others/ca/album/track/' + albumId + '/true/' + page + '/' + pageSize,
      {
        headers: { 'User-Agent': TING_UA, Accept: 'application/json' },
        timeoutMs: 20000,
      }
    );
    if (resp.status !== 200) return null;
    var data = parseJson(resp.body);
    if (!data || Number(data.ret) !== 0) return null;
    var tracks = data.tracks || {};
    var result = {
      list: tracks.list || [],
      maxPage: Number(tracks.maxPageId || 0),
      total: Number(tracks.totalCount || 0),
    };
    albumPages[key] = result;
    return result;
  }

  function findTrackDirect(page, chapterId) {
    var list = (page && page.list) || [];
    for (var i = 0; i < list.length; i++) {
      if (String(list[i].trackId) === chapterId) return directOf(list[i]);
    }
    return '';
  }

  async function directFromAlbum(albumId, chapterId, order) {
    var pageSize = 200;
    var tried = {};
    if (order > 0) {
      var startPage = Math.ceil(order / pageSize);
      tried[startPage] = 1;
      var hit = findTrackDirect(await albumPage(albumId, startPage, pageSize), chapterId);
      if (hit) return hit;
    }
    for (var page = 1; page <= 20; page++) {
      if (tried[page]) continue;
      var data = await albumPage(albumId, page, pageSize);
      if (!data || !data.list.length) break;
      var found = findTrackDirect(data, chapterId);
      if (found) return found;
      if (data.maxPage && page >= data.maxPage) break;
      if (!data.maxPage && data.list.length < pageSize) break;
    }
    return '';
  }

  // 连 bookId 都没有时，用 trackId 换回所属专辑与集号。
  async function trackRef(trackId) {
    try {
      var resp = await http.get(WEB + '/revision/track/simple', {
        params: { trackId: trackId },
        headers: WEB_HEADERS,
        timeoutMs: 15000,
      });
      if (resp.status !== 200) return null;
      var data = parseJson(resp.body);
      if (!data || Number(data.ret) !== 200) return null;
      var body = data.data || {};
      var album = body.albumInfo || {};
      var track = body.trackInfo || {};
      return {
        albumId: String(album.albumId || ''),
        order: Number(track.positionInAlbum || 0),
      };
    } catch (e) {
      log('ximalaya track ref failed: ' + e);
      return null;
    }
  }

  async function audio(params) {
    var p = params || {};
    var trackId = String(p.chapterId || '');
    if (!trackId) throw new Error('缺少声音 ID');
    var albumId = String(p.albumId || p.bookId || '');
    var order = Number(p.order || 0);

    // 1) 播放页：登录态下能拿到会员/已购的地址
    try {
      var resp = await http.get(WEB + '/mobile-playpage/track/v3/baseInfo/' + Date.now(), {
        params: { device: 'web', trackId: trackId, trackQualityLevel: 1 },
        headers: WEB_HEADERS,
        timeoutMs: 20000,
      });
      if (resp.status === 200) {
        var data = parseJson(resp.body);
        var info = data && data.trackInfo;
        var urls = playUrlCandidates(info && info.playUrlList);
        if (urls.length) return stream(urls[0]);
      }
      log('ximalaya playpage miss ' + trackId + ': ' + String(resp.body || '').slice(0, 120));
    } catch (e) {
      log('ximalaya playpage failed: ' + e);
    }

    // 2) 章节透传的直链（附加字段还在时最省事）
    var passed = firstHttpUrl(p.direct, p.playUrl);
    if (passed) return stream(passed);

    // 3) 回专辑翻章节拿直链
    if (albumId) {
      var fromAlbum = await directFromAlbum(albumId, trackId, order);
      if (fromAlbum) return stream(fromAlbum);
    }

    // 4) 只有 trackId 时先查它属于哪张专辑
    var ref = await trackRef(trackId);
    if (ref && ref.albumId) {
      var fromRef = await directFromAlbum(ref.albumId, trackId, ref.order);
      if (fromRef) return stream(fromRef);
    }

    throw new Error('未取到音频地址（声音 ' + trackId + '），可能是会员或付费内容，请先在源页面登录');
  }

  // ---------------- 字幕（AI 文稿） ----------------
  //
  // PC 客户端的「AI文稿」= 网页版没有的字幕源：
  //   GET https://pc.ximalaya.com/pc-application-server/track/documentInfo?trackId=&isSecretAIDoc=true
  //   → data.aiDocumentUrl（签名 txt），正文是 DES-ECB 密文的 JSON：
  //     [{"start":816,"end":32896,"text":"…"}]（毫秒），正好是 subtitles 契约。
  // 宿主沙箱没有 DES，这里用纯 JS 解（PKCS#7，key = "xmly&asr&track&2022@#$%^&" 前 8 字节）。

  var PC = 'https://pc.ximalaya.com';
  var PC_UA =
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'ximalaya-pc/4.0.11 Chrome/108.0.5359.215 Electron/22.0.0 Safari/537.36';
  var PC_HEADERS = { 'User-Agent': PC_UA, Accept: 'application/json' };
  var DES_KEY = 'xmly&asr';

  var subtitleCache = {};

  var DES = (function () {
    var PC1 = [
      57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18,
      10, 2, 59, 51, 43, 35, 27, 19, 11, 3, 60, 52, 44, 36,
      63, 55, 47, 39, 31, 23, 15, 7, 62, 54, 46, 38, 30, 22,
      14, 6, 61, 53, 45, 37, 29, 21, 13, 5, 28, 20, 12, 4,
    ];
    var PC2 = [
      14, 17, 11, 24, 1, 5, 3, 28, 15, 6, 21, 10,
      23, 19, 12, 4, 26, 8, 16, 7, 27, 20, 13, 2,
      41, 52, 31, 37, 47, 55, 30, 40, 51, 45, 33, 48,
      44, 49, 39, 56, 34, 53, 46, 42, 50, 36, 29, 32,
    ];
    var SHIFTS = [1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1];
    var IP = [
      58, 50, 42, 34, 26, 18, 10, 2, 60, 52, 44, 36, 28, 20, 12, 4,
      62, 54, 46, 38, 30, 22, 14, 6, 64, 56, 48, 40, 32, 24, 16, 8,
      57, 49, 41, 33, 25, 17, 9, 1, 59, 51, 43, 35, 27, 19, 11, 3,
      61, 53, 45, 37, 29, 21, 13, 5, 63, 55, 47, 39, 31, 23, 15, 7,
    ];
    var FP = [
      40, 8, 48, 16, 56, 24, 64, 32, 39, 7, 47, 15, 55, 23, 63, 31,
      38, 6, 46, 14, 54, 22, 62, 30, 37, 5, 45, 13, 53, 21, 61, 29,
      36, 4, 44, 12, 52, 20, 60, 28, 35, 3, 43, 11, 51, 19, 59, 27,
      34, 2, 42, 10, 50, 18, 58, 26, 33, 1, 41, 9, 49, 17, 57, 25,
    ];
    var E = [
      32, 1, 2, 3, 4, 5, 4, 5, 6, 7, 8, 9,
      8, 9, 10, 11, 12, 13, 12, 13, 14, 15, 16, 17,
      16, 17, 18, 19, 20, 21, 20, 21, 22, 23, 24, 25,
      24, 25, 26, 27, 28, 29, 28, 29, 30, 31, 32, 1,
    ];
    var P = [
      16, 7, 20, 21, 29, 12, 28, 17, 1, 15, 23, 26, 5, 18, 31, 10,
      2, 8, 24, 14, 32, 27, 3, 9, 19, 13, 30, 6, 22, 11, 4, 25,
    ];
    var SBOX = [
      [14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7,
        0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8,
        4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0,
        15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13],
      [15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10,
        3, 13, 4, 7, 15, 2, 8, 14, 12, 0, 1, 10, 6, 9, 11, 5,
        0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15,
        13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9],
      [10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8,
        13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1,
        13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7,
        1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12],
      [7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15,
        13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9,
        10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4,
        3, 15, 0, 6, 10, 1, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14],
      [2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9,
        14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6,
        4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14,
        11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3],
      [12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11,
        10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8,
        9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6,
        4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13],
      [4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1,
        13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6,
        1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2,
        6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12],
      [13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7,
        1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2,
        7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8,
        2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11],
    ];

    function permute(bits, table) {
      var out = new Array(table.length);
      for (var i = 0; i < table.length; i++) out[i] = bits[table[i] - 1];
      return out;
    }

    function bytesToBits(bytes, offset) {
      var bits = new Array(64);
      for (var i = 0; i < 8; i++) {
        var b = bytes[offset + i];
        bits[i * 8] = (b >> 7) & 1;
        bits[i * 8 + 1] = (b >> 6) & 1;
        bits[i * 8 + 2] = (b >> 5) & 1;
        bits[i * 8 + 3] = (b >> 4) & 1;
        bits[i * 8 + 4] = (b >> 3) & 1;
        bits[i * 8 + 5] = (b >> 2) & 1;
        bits[i * 8 + 6] = (b >> 1) & 1;
        bits[i * 8 + 7] = b & 1;
      }
      return bits;
    }

    function bitsToBytes(bits, out, offset) {
      for (var i = 0; i < 8; i++) {
        var v = 0;
        for (var j = 0; j < 8; j++) v = (v << 1) | bits[i * 8 + j];
        out[offset + i] = v;
      }
    }

    function rotl(bits, n) {
      return bits.slice(n).concat(bits.slice(0, n));
    }

    function xorBits(a, b) {
      var out = new Array(a.length);
      for (var i = 0; i < a.length; i++) out[i] = a[i] ^ b[i];
      return out;
    }

    function feistel(r32, subkey) {
      var x = xorBits(permute(r32, E), subkey);
      var s = new Array(32);
      for (var i = 0; i < 8; i++) {
        var o = i * 6;
        var row = (x[o] << 1) | x[o + 5];
        var col = (x[o + 1] << 3) | (x[o + 2] << 2) | (x[o + 3] << 1) | x[o + 4];
        var v = SBOX[i][row * 16 + col];
        s[i * 4] = (v >> 3) & 1;
        s[i * 4 + 1] = (v >> 2) & 1;
        s[i * 4 + 2] = (v >> 1) & 1;
        s[i * 4 + 3] = v & 1;
      }
      return permute(s, P);
    }

    function keySchedule(keyBytes) {
      var kb = bytesToBits(keyBytes, 0);
      var pc1 = permute(kb, PC1);
      var c = pc1.slice(0, 28);
      var d = pc1.slice(28);
      var keys = [];
      for (var i = 0; i < 16; i++) {
        c = rotl(c, SHIFTS[i]);
        d = rotl(d, SHIFTS[i]);
        keys.push(permute(c.concat(d), PC2));
      }
      return keys;
    }

    function decryptBlock(bytes, offset, keys, out) {
      var ip = permute(bytesToBits(bytes, offset), IP);
      var l = ip.slice(0, 32);
      var r = ip.slice(32);
      for (var i = 15; i >= 0; i--) {
        var nl = r;
        r = xorBits(l, feistel(r, keys[i]));
        l = nl;
      }
      bitsToBytes(permute(r.concat(l), FP), out, offset);
    }

    function utf8Of(bytes) {
      if (typeof bytesToUtf8 === 'function') {
        try {
          return String(bytesToUtf8(bytes));
        } catch (e) {
          // 落到下面的手写解码
        }
      }
      var s = '';
      for (var i = 0; i < bytes.length;) {
        var b = bytes[i];
        if (b < 0x80) {
          s += String.fromCharCode(b);
          i += 1;
        } else if (b >= 0xc0 && b < 0xe0 && i + 1 < bytes.length) {
          s += String.fromCharCode(((b & 0x1f) << 6) | (bytes[i + 1] & 0x3f));
          i += 2;
        } else if (b >= 0xe0 && b < 0xf0 && i + 2 < bytes.length) {
          s += String.fromCharCode(((b & 0x0f) << 12) | ((bytes[i + 1] & 0x3f) << 6) | (bytes[i + 2] & 0x3f));
          i += 3;
        } else if (b >= 0xf0 && i + 3 < bytes.length) {
          var cp = ((b & 0x07) << 18) | ((bytes[i + 1] & 0x3f) << 12) | ((bytes[i + 2] & 0x3f) << 6) | (bytes[i + 3] & 0x3f);
          cp -= 0x10000;
          s += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
          i += 4;
        } else {
          i += 1;
        }
      }
      return s;
    }

    function decryptHex(hex, key) {
      var clean = String(hex || '').replace(/[^0-9a-fA-F]/g, '');
      if (!clean || clean.length % 16 !== 0) return '';
      var n = clean.length / 2;
      var data = new Uint8Array(n);
      for (var i = 0; i < n; i++) data[i] = parseInt(clean.substr(i * 2, 2), 16);
      var keyBytes = key;
      if (typeof key === 'string') {
        keyBytes = new Uint8Array(8);
        for (var k = 0; k < 8 && k < key.length; k++) keyBytes[k] = key.charCodeAt(k) & 0xff;
      }
      var keys = keySchedule(keyBytes);
      var out = new Uint8Array(n);
      for (var off = 0; off < n; off += 8) decryptBlock(data, off, keys, out);
      var pad = out[n - 1];
      var len = pad >= 1 && pad <= 8 && n >= pad ? n - pad : n;
      return utf8Of(out.subarray(0, len));
    }

    return { decryptHex: decryptHex };
  })();

  function parseCues(plain) {
    var list = parseJson(plain);
    if (!list || !list.length) return [];
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var item = list[i] || {};
      var text = String(item.text || '').replace(/\s+$/, '');
      var start = Number(item.start);
      if (!text || !isFinite(start) || start < 0) continue;
      // 文稿末尾会带一行版本水印，不该当字幕显示
      if (text.indexOf('文稿版本') === 0) continue;
      var end = Number(item.end);
      out.push({ start: start, end: isFinite(end) && end > start ? end : start, text: text });
    }
    return out;
  }

  var subtitleOrder = [];

  function cacheCues(trackId, cues) {
    subtitleCache[trackId] = cues;
    subtitleOrder.push(trackId);
    while (subtitleOrder.length > 8) delete subtitleCache[subtitleOrder.shift()];
  }

  function headerValue(headers, name) {
    if (!headers) return '';
    for (var k in headers) {
      if (Object.prototype.hasOwnProperty.call(headers, k) && k.toLowerCase() === name) {
        return String(headers[k]);
      }
    }
    return '';
  }

  // 文稿 txt 会 302 跳到临时 CDN，这里自己跟（不依赖宿主是否跟随重定向）。
  async function fetchText(url, hops) {
    var resp = await http.get(url, {
      headers: { 'User-Agent': TING_UA },
      timeoutMs: 20000,
    });
    var status = Number(resp.status);
    if (status >= 300 && status < 400 && (hops || 0) < 4) {
      var loc = headerValue(resp.headers, 'location');
      if (!loc) return '';
      if (loc.indexOf('//') === 0) loc = 'https:' + loc;
      else if (loc.charAt(0) === '/') loc = WEB + loc;
      return fetchText(loc, (hops || 0) + 1);
    }
    if (status !== 200) {
      log('ximalaya ai doc http ' + status);
      return '';
    }
    return String(resp.body || '');
  }

  async function subtitles(params) {
    var p = params || {};
    var trackId = String(p.chapterId || p.trackId || '');
    if (!trackId) return [];
    if (subtitleCache[trackId]) return subtitleCache[trackId];

    var docUrl = '';
    try {
      var info = await http.get(PC + '/pc-application-server/track/documentInfo', {
        params: { trackId: trackId, isSecretAIDoc: true },
        headers: PC_HEADERS,
        timeoutMs: 15000,
      });
      if (info.status === 200) {
        var data = parseJson(info.body);
        docUrl = httpsify(data && data.data && data.data.aiDocumentUrl);
      }
    } catch (e) {
      log('ximalaya documentInfo failed: ' + e);
    }
    if (!isHttpUrl(docUrl)) return [];

    try {
      var text = await fetchText(docUrl, 0);
      if (!text) return [];
      var cues = parseCues(DES.decryptHex(text.trim(), DES_KEY));
      if (cues.length) cacheCues(trackId, cues);
      return cues;
    } catch (e) {
      log('ximalaya ai doc failed: ' + e);
      return [];
    }
  }

  // ---------------- 注册 ----------------

  registerSource({
    id: 'ximalaya',

    loginUrl: 'https://m.ximalaya.com/login',
    loginDesktop: false,
    loginAltUrl: 'https://www.ximalaya.com/login',

    async checkLogin() {
      var resp = await http.get(WEB + '/revision/main/getCurrentUser', {
        headers: WEB_HEADERS,
        timeoutMs: 15000,
      });
      if (resp.status !== 200) throw new Error('还没有登录喜马拉雅');
      var data = parseJson(resp.body);
      if (!data || Number(data.ret) !== 200) throw new Error('还没有登录喜马拉雅');
      var user = data.data || {};
      return user.nickname || user.mobile || true;
    },

    search: search,
    chapters: chapters,
    audio: audio,
    subtitles: subtitles,
  });
})();
