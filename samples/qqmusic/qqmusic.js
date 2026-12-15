// QQ音乐接口源：搜索 / 榜单 / 播放地址 / 官方登录。
//
// 已实测的接口（2026-12-13）：
//   - 搜索 musicu.fcg DoSearchForQQMusicDesktop：匿名返回空列表，必须登录
//   - 联想 c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg：匿名可用，搜索兜底
//   - 榜单 musicu.fcg musicToplist.ToplistInfoServer/GetDetail：匿名可用
//   - 播放 vkey.GetVkeyServer/CgiGetVkey：匿名只给部分曲目（热门歌 errType 104003），
//     登录后按账号权限给；CDN 需要 Referer: https://y.qq.com/
;(function () {
  'use strict';

  var SITE = 'https://y.qq.com';
  var MU = 'https://u.y.qq.com/cgi-bin/musicu.fcg';
  var SMARTBOX = 'https://c.y.qq.com/splcloud/fcgi-bin/smartbox_new.fcg';
  var STREAM = 'https://ws.stream.qqmusic.qq.com/';
  var WEB_UA =
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'Chrome/126.0.0.0 Safari/537.36';

  var WEB_HEADERS = {
    'User-Agent': WEB_UA,
    Referer: SITE + '/',
    Origin: SITE,
    Accept: 'application/json',
  };

  function parseJson(text) {
    try {
      return JSON.parse(text);
    } catch (e) {
      return null;
    }
  }

  function httpsify(url) {
    var s = String(url || '').trim();
    if (!s) return '';
    if (s.indexOf('//') === 0) return 'https:' + s;
    if (s.indexOf('http://') === 0) return 'https://' + s.slice(7);
    return s;
  }

  // songmid → media mid：取播放地址时必须用它拼 filename，进程内记住一份，
  // 免得宿主的章节附加字段 LRU 把 media mid 淘汰掉。
  var mediaMids = {};
  var mediaMidKeys = [];

  function cookieMap() {
    var out = {};
    try {
      if (typeof cookies !== 'function') return out;
      var raw = cookies('https://y.qq.com/');
      if (typeof raw !== 'string' || !raw) return out;
      var parts = raw.split(';');
      for (var i = 0; i < parts.length; i++) {
        var idx = parts[i].indexOf('=');
        if (idx <= 0) continue;
        out[parts[i].slice(0, idx).trim()] = parts[i].slice(idx + 1).trim();
      }
    } catch (e) {
      // 老宿主没有 cookies()，按未登录处理
    }
    return out;
  }

  // uin 在 cookie 里是 o0123... 形式，接口要纯数字
  function uinOf(map) {
    var raw = map.uin || map.p_uin || map.wuin || '';
    var digits = String(raw).replace(/^o/, '');
    return /^\d+$/.test(digits) ? digits : '';
  }

  function skeyOf(map) {
    return map.qqmusic_key || map.skey || map.p_skey || '';
  }

  // g_tk = hash33(skey)，老 GET 接口要
  function gTk(skey) {
    var hash = 5381;
    for (var i = 0; i < skey.length; i++) {
      hash += (hash << 5) + skey.charCodeAt(i);
    }
    return (hash & 0x7fffffff) >>> 0;
  }

  function loginState() {
    var map = cookieMap();
    var raw = '';
    try {
      if (typeof cookies === 'function') raw = String(cookies('https://y.qq.com/') || cookies('https://qq.com/') || '');
    } catch (e) {
      raw = '';
    }
    return { uin: uinOf(map), skey: skeyOf(map), map: map, rawCookies: raw };
  }

  // musicu.fcg 的统一调用：{module, method, param} → req.data
  async function musicu(module, method, param) {
    var state = loginState();
    var comm = { ct: 24, cv: 0, format: 'json' };
    if (state.uin) comm.uin = state.uin;
    var headers = WEB_HEADERS;
    // 登录态可能落在 .qq.com 域上，u.y.qq.com 未必自动带；显式带一次更稳。
    if (state.rawCookies) {
      headers = {
        'User-Agent': WEB_UA,
        Referer: SITE + '/',
        Origin: SITE,
        Accept: 'application/json',
        Cookie: state.rawCookies,
      };
    }
    var resp = await http.post(MU, {
      json: { comm: comm, req: { module: module, method: method, param: param } },
      headers: headers,
      timeoutMs: 20000,
    });
    var data = parseJson(resp.body);
    if (!data) throw new Error('QQ音乐返回的不是 JSON: HTTP ' + resp.status);
    if (data.code !== undefined && data.code !== 0) throw new Error('QQ音乐请求失败: code=' + data.code);
    var req = data.req || {};
    if (req.code && req.code !== 0) throw new Error('QQ音乐接口失败: code=' + req.code);
    return req.data || {};
  }

  function coverOf(albumMid) {
    if (!albumMid) return '';
    return 'https://y.gtimg.cn/music/photo_new/T002R300x300M000' + albumMid + '.jpg';
  }

  function singersOf(song) {
    var list = song.singer || [];
    var names = [];
    for (var i = 0; i < list.length; i++) names.push(list[i].name || '');
    return names.join(' / ');
  }

  // 客户端用 action.switch 位掩码判断权限：bit0（去掉最高位后）= play_lq。
  // pay.pay_play 不可靠（0 也可能取不到地址），这里用它筛出真正能播的曲子。
  function canPlayLq(track) {
    var sw = Number((track.action && track.action.switch) || 0);
    if (!sw) return true;
    var bits = sw.toString(2).split('');
    bits.pop();
    bits.reverse();
    return parseInt(bits[0], 10) === 1;
  }

  function toBook(song, extra) {
    var mid = song.mid || song.songmid || '';
    if (!mid) return null;
    var name = song.name || song.title || song.songname || '';
    if (!name) return null;
    var album = song.album || {};
    var duration = Number(song.interval || song.duration || 0);
    var mediaMid = (song.file && song.file.media_mid) || (song.vs && song.vs[0]) || '';
    if (mediaMid) {
      if (!mediaMids[mid]) mediaMidKeys.push(mid);
      mediaMids[mid] = mediaMid;
      while (mediaMidKeys.length > 200) delete mediaMids[mediaMidKeys.shift()];
    }
    var book = {
      id: mid,
      bookTitle: name,
      bookImage: coverOf(album.mid || song.albummid),
      bookAnchor: singersOf(song),
      bookDesc: (album.name || song.albumname || '') + (song.subtitle ? ' · ' + song.subtitle : ''),
      count: 1,
      // 透传给 chapters / audio
      songmid: mid,
      duration: duration,
      // 试听文件名用的是 media mid（vs[0] / file.media_mid），不是歌曲 mid
      mediaMid: mediaMid,
      // 实测：pay_play === 0 才能直接播，1 是付费/会员专享（取地址必 104003）
      payPlay: song.pay && song.pay.pay_play !== undefined ? Number(song.pay.pay_play) : 0,
      // 真正的可播判据：action.switch 的 play_lq 位
      playable: canPlayLq(song),
    };
    if (extra) {
      for (var k in extra) {
        if (Object.prototype.hasOwnProperty.call(extra, k)) book[k] = extra[k];
      }
    }
    return book;
  }

  // ---------------- 搜索 ----------------

  async function searchApi(keyword, page, limit) {
    var data = await musicu('music.search.SearchCgiService', 'DoSearchForQQMusicDesktop', {
      query: keyword,
      num_per_page: limit,
      page_num: page,
      search_type: 0,
    });
    var body = data.body || {};
    var list = (body.song && body.song.list) || [];
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var book = toBook(list[i]);
      if (book) out.push(book);
    }
    return out;
  }

  // 匿名联想接口：搜索为空时兜底，只给几条
  async function searchSmartbox(keyword) {
    var state = loginState();
    var resp = await http.get(SMARTBOX, {
      params: {
        key: keyword,
        format: 'json',
        g_tk: gTk(state.skey),
        loginUin: state.uin || '0',
        hostUin: '0',
        inCharset: 'utf8',
        outCharset: 'utf-8',
        notice: '0',
        platform: 'yqq.json',
        needNewCode: '0',
      },
      headers: WEB_HEADERS,
      timeoutMs: 15000,
    });
    var data = parseJson(resp.body);
    var songs = (data && data.data && data.data.song && data.data.song.itemlist) || [];
    var out = [];
    for (var i = 0; i < songs.length; i++) {
      var book = toBook(songs[i]);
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

    try {
      var list = await searchApi(keyword, page, limit);
      if (list.length) return list;
    } catch (e) {
      log('qqmusic search failed: ' + e);
    }
    if (page > 1) return [];
    var fallback = await searchSmartbox(keyword);
    if (fallback.length) log('qqmusic search: 已回落到联想接口（登录后可用完整搜索）');
    return fallback;
  }

  // ---------------- 榜单 ----------------

  async function topSongs(topId, limit, offset) {
    var data = await musicu('musicToplist.ToplistInfoServer', 'GetDetail', {
      topId: Number(topId),
      offset: Number(offset || 0),
      num: Math.max(1, Math.min(100, Number(limit || 50))),
      period: '',
    });
    var list = data.songInfoList || data.songlist || [];
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var book = toBook(list[i] || {}, { rank: (offset || 0) + i + 1 });
      if (book) out.push(book);
    }
    return { songs: out, rawCount: list.length };
  }

  // ---------------- 电台（发现页的主体） ----------------

  // 电台目录是服务端直出在 window.__INITIAL_DATA__ 里的，登录与否都能拿。
  var radioCache = null;
  var radioCacheAt = 0;

  function jsonAfter(html, marker) {
    var start = html.indexOf(marker);
    if (start < 0) return null;
    var open = html.indexOf('{', start);
    if (open < 0) return null;
    var depth = 0;
    var inStr = false;
    var esc = false;
    for (var i = open; i < html.length; i++) {
      var ch = html.charAt(i);
      if (inStr) {
        if (esc) esc = false;
        else if (ch === '\\') esc = true;
        else if (ch === '"') inStr = false;
        continue;
      }
      if (ch === '"') inStr = true;
      else if (ch === '{') depth++;
      else if (ch === '}') {
        depth--;
        if (depth === 0) return parseJson(html.slice(open, i + 1));
      }
    }
    return null;
  }

  async function radioCatalog() {
    if (radioCache && Date.now() - radioCacheAt < 10 * 60 * 1000) return radioCache;
    var resp = await http.get(SITE + '/n/ryqq_v2/radio', {
      headers: { 'User-Agent': WEB_UA, Referer: SITE + '/' },
      timeoutMs: 20000,
    });
    var data = jsonAfter(String(resp.body || ''), 'window.__INITIAL_DATA__');
    var cats = (data && data.radio_list) || [];
    if (!cats.length) throw new Error('没有解析到电台目录: HTTP ' + resp.status);
    radioCache = cats;
    radioCacheAt = Date.now();
    return cats;
  }

  function radioBooks(cat) {
    var list = (cat && cat.list) || [];
    var out = [];
    for (var i = 0; i < list.length; i++) {
      var it = list[i] || {};
      if (!it.id) continue;
      out.push({
        id: 'radio:' + it.id,
        bookTitle: it.title || ('电台 ' + it.id),
        bookImage: httpsify(it.pic_url),
        bookAnchor: it.listenNumStr ? it.listenNumStr + '人在听' : '',
        bookDesc: (cat && cat.title ? cat.title + ' · ' : '') + (it.listenDesc || ''),
        count: 0,
        radioId: String(it.id),
        category: cat && cat.title ? cat.title : '',
      });
    }
    return out;
  }

  // 网页播放器取电台歌曲走 music.radioProxy.MbTrackRadioSvr；pf.radiosvr 是另一个池子
  // （英文歌居多、付费曲也多）。两路合并，能多凑一些可完整播放的歌。
  async function radioBatch(radioId, firstplay) {
    // 两个接口并行请求，省掉一半等待时间
    var results = await Promise.all([
      musicu('music.radioProxy.MbTrackRadioSvr', 'get_radio_track', {
        id: Number(radioId),
        firstplay: firstplay,
        num: 9,
      }).catch(function (e) {
        log('qqmusic radio proxy failed: ' + e);
        return null;
      }),
      musicu('pf.radiosvr', 'GetRadiosonglist', {
        id: Number(radioId),
        firstplay: firstplay,
        num: 19,
      }).catch(function (e) {
        log('qqmusic radio fallback failed: ' + e);
        return null;
      }),
    ]);
    if (results[0] === null && results[1] === null) throw new Error('电台请求失败，请稍后重试');
    var out = [];
    var proxied = (results[0] && results[0].tracks) || [];
    for (var i = 0; i < proxied.length; i++) out.push(proxied[i]);
    var extra = (results[1] && (results[1].track_list || results[1].songlist)) || [];
    for (var j = 0; j < extra.length; j++) out.push(extra[j]);
    return out;
  }

  // 电台是流式的：单次只给几首，反复调用会不断出新的歌，这里累积到目标数量。
  // 付费曲只给试听（约 1 分钟），直接剔除，保证每首都完整。
  async function radioSongs(radioId, target) {
    var want = Math.max(20, Math.min(300, Number(target || 120)));
    var out = [];
    var seen = {};
    var rounds = Math.min(Math.ceil(want / 8) + 4, 11);
    var idle = 0;
    var paidSkipped = 0;
    for (var r = 0; r < rounds && out.length < want; r++) {
      var list;
      try {
        list = await radioBatch(radioId, r % 2 === 0 ? 1 : 0);
      } catch (e) {
        log('qqmusic radio round ' + r + ' failed: ' + e);
        break;
      }
      if (!list.length) break;
      var added = 0;
      for (var i = 0; i < list.length; i++) {
        var book = toBook(list[i]);
        if (!book || seen[book.songmid]) continue;
        seen[book.songmid] = 1;
        // 不能完整播放的（付费/无版权）只给试听片段，干脆不进队列
        if (!book.playable) {
          paidSkipped++;
          continue;
        }
        out.push(book);
        added++;
      }
      // 偶发一轮全是重复，换一轮继续；连续三轮没新歌才认到底
      if (added) idle = 0;
      else if (++idle >= 3) break;
      if (out.length < want) await sleep(150);
    }
    if (paidSkipped) log('qqmusic radio ' + radioId + ': 跳过 ' + paidSkipped + ' 首付费/试听曲');
    return out.slice(0, want);
  }

  // ---------------- 章节 ----------------

  async function chapterItems(params) {
    var p = params || {};
    var bookId = String(p.bookId || '');
    if (!bookId) throw new Error('缺少歌曲 ID');

    if (bookId.indexOf('radio:') === 0) {
      var songs = await radioSongs(bookId.slice(6), 150);
      var chaptersOut = [];
      for (var r = 0; r < songs.length; r++) {
        chaptersOut.push({
          chapter_id: songs[r].songmid,
          title: songs[r].bookTitle,
          order: r + 1,
          duration: Number(songs[r].duration || 0),
          songmid: songs[r].songmid,
          mediaMid: songs[r].mediaMid || '',
          bookTitle: songs[r].bookTitle,
          anchor: songs[r].bookAnchor,
          cover: songs[r].bookImage,
        });
      }
      if (!chaptersOut.length) {
        throw new Error('这个电台的曲目基本都是会员专享，当前账号没有可完整播放的歌');
      }
      return chaptersOut;
    }

    if (bookId.indexOf('top:') === 0) {
      var top = (await topSongs(bookId.slice(4), 100)).songs;
      var topOut = [];
      for (var t = 0; t < top.length; t++) {
        topOut.push({
          chapter_id: top[t].songmid,
          title: top[t].bookTitle,
          order: t + 1,
          duration: Number(top[t].duration || 0),
          songmid: top[t].songmid,
          bookTitle: top[t].bookTitle,
          anchor: top[t].bookAnchor,
          cover: top[t].bookImage,
        });
      }
      return topOut;
    }

    // 单曲当书：一章，标题等信息来自 search 透传的附加字段
    return [
      {
        chapter_id: bookId,
        title: String(p.bookTitle || p.name || bookId),
        order: 1,
        duration: Number(p.duration || 0),
        songmid: bookId,
        bookTitle: String(p.bookTitle || ''),
        anchor: String(p.bookAnchor || ''),
        cover: String(p.bookImage || ''),
      },
    ];
  }

  // 新宿主每次只取一批电台推荐；cursor 是批号，不是稳定的歌曲偏移。
  async function chapters(params) {
    var p = params || {};
    var size = Number(p.size || 0);
    if (!size) return chapterItems(p); // 兼容尚未支持分页的宿主
    var page = Math.max(1, Number(p.page || 1));
    var bookId = String(p.bookId || '');
    if (bookId.indexOf('radio:') === 0) {
      var tracks = await radioBatch(bookId.slice(6), page === 1 ? 1 : 0);
      var out = [];
      var seen = {};
      for (var i = 0; i < tracks.length && out.length < size; i++) {
        var book = toBook(tracks[i]);
        if (!book || !book.playable || seen[book.songmid]) continue;
        seen[book.songmid] = true;
        out.push({
          chapter_id: book.songmid,
          title: book.bookTitle,
          order: (page - 1) * size + out.length + 1,
          duration: book.duration,
          songmid: book.songmid,
          mediaMid: book.mediaMid,
          anchor: book.bookAnchor,
          cover: book.bookImage,
        });
      }
      return { items: out, nextCursor: String(page + 1), isStream: true };
    }
    if (bookId.indexOf('top:') === 0) {
      var top = await topSongs(bookId.slice(4), size, (page - 1) * size);
      return {
        items: top.songs.map(function (book) {
          return { chapter_id: book.songmid, title: book.bookTitle,
            order: book.rank, duration: book.duration,
            songmid: book.songmid, mediaMid: book.mediaMid, anchor: book.bookAnchor, cover: book.bookImage };
        }),
        nextCursor: top.rawCount === size ? String(page + 1) : null,
      };
    }
    var all = await chapterItems(p);
    var offset = (page - 1) * size;
    return {
      items: all.slice(offset, offset + size),
      nextCursor: offset + size < all.length ? String(page + 1) : null,
    };
  }

  // ---------------- 播放 ----------------

  // 网页播放器每次请求都用随机 10 位 guid，不是 cookie 里的值
  function randomGuid() {
    return String(Math.floor(Math.random() * 9e9) + 1e9).slice(0, 10);
  }

  function pickPurl(data) {
    var infos = data.midurlinfo || data.midUrlInfo || [];
    var info = infos[0] || {};
    var purl = String(info.purl || data.purl || data.url || '');
    return { purl: purl, code: Number(info.result || info.code || 0) };
  }

  function vkeyHeaders(state) {
    return state.rawCookies
      ? {
          'User-Agent': WEB_UA,
          Referer: SITE + '/',
          Origin: SITE,
          Accept: 'application/json',
          Cookie: state.rawCookies,
        }
      : WEB_HEADERS;
  }

  function withField(obj, key, value) {
    var out = {};
    for (var k in obj) {
      if (Object.prototype.hasOwnProperty.call(obj, k)) out[k] = obj[k];
    }
    out[key] = value;
    return out;
  }

  async function vkeyOnce(state, mid, param, viaLegacy, authst) {
    var uin = state.uin || '0';
    var resp;
    if (viaLegacy) {
      resp = await http.post(MU, {
        json: {
          comm: { ct: 24, cv: 0, format: 'json', uin: uin },
          req: { module: 'vkey.GetVkeyServer', method: 'CgiGetVkey', param: param },
        },
        headers: vkeyHeaders(state),
        timeoutMs: 20000,
      });
    } else {
      var comm = { ct: 24, cv: 0, format: 'json', uin: uin };
      if (state.uin) {
        // 网页的取值链是 skey || qqmusic_key；只在 QQ 登录时往往没有 skey，
        // 用 skey 算出来会是 5381，服务端就会把请求当匿名（→ 104003）。
        comm.g_tk = gTk(skeyOf(state.map));
        comm.g_tk_new_20200303 = gTk(state.map.qqmusic_key || state.map.p_skey || state.map.skey || '');
        if (authst && typeof base64Encode === 'function') {
          comm.authst = base64Encode(skeyOf(state.map));
        }
      }
      resp = await http.post(MU, {
        json: {
          comm: comm,
          req: { module: 'music.vkey.GetVkey', method: 'GetUrl', param: param },
        },
        headers: vkeyHeaders(state),
        timeoutMs: 20000,
      });
    }
    var body = parseJson(resp.body) || {};
    var req = body.req || {};
    var sips = (req.data && req.data.sip) || [];
    return {
      needLogin: Number(req.code) === 1000,
      picked: pickPurl(req.data || {}),
      sips: sips,
    };
  }

  // QQ 会返回多个 CDN 节点，第一个未必有这个文件（实测会 404）。
  // 逐个节点发 1 字节 Range 探测，返回第一个真正能出流的地址。
  async function pickPlayableUrl(purl, sips) {
    var hosts = [];
    for (var i = 0; i < (sips || []).length && i < 4; i++) {
      if (sips[i]) hosts.push(sips[i]);
    }
    hosts.push(STREAM);
    for (var h = 0; h < hosts.length; h++) {
      var base = hosts[h];
      if (base.indexOf('http') !== 0) base = STREAM;
      var candidate = base + purl;
      if (candidate.indexOf('http://') === 0) candidate = 'https://' + candidate.slice(7);
      try {
        var probe = await http.get(candidate, {
          headers: { Range: 'bytes=0-1', Referer: SITE + '/' },
          timeoutMs: 8000,
        });
        var status = Number(probe.status);
        if (status === 200 || status === 206) return candidate;
        log('qqmusic cdn ' + (h + 1) + '/' + hosts.length + ' HTTP ' + status);
      } catch (e) {
        log('qqmusic cdn ' + (h + 1) + ' failed: ' + e);
      }
    }
    return '';
  }

  // 只知道 songmid 时，用它换回 media mid（拼播放文件名必需）。
  async function mediaMidOf(mid) {
    try {
      var data = await musicu('music.pf_song_detail_svr', 'get_song_detail', { song_mid: mid });
      var json = JSON.stringify(data || {});
      var m = /"media_mid":"([^"]+)"/.exec(json);
      return m ? m[1] : '';
    } catch (e) {
      log('qqmusic media mid lookup failed: ' + e);
      return '';
    }
  }

  async function audio(params) {
    var p = params || {};
    var mid = String(p.songmid || p.chapterId || '');
    if (!mid) throw new Error('缺少歌曲 mid');
    var state = loginState();
    var guid = randomGuid();
    var uin = state.uin || '0';
    var mediaMid = String(p.mediaMid || mediaMids[mid] || '');

    if (!mediaMid) {
      mediaMid = await mediaMidOf(mid);
      if (mediaMid) mediaMids[mid] = mediaMid;
    }
    if (!mediaMid) mediaMid = mid;

    // 实测唯一稳定能出声的是老接口 + filename：
    //   CgiGetVkey + filename ['M500<media_mid>.mp3']
    //   不带 filename 一律 104009/104003
    var base = { guid: guid, songmid: [mid], songtype: [0], uin: uin, loginflag: 1, platform: '20' };
    var attempts = [
      { tag: 'm500', param: withField(base, 'filename', ['M500' + mediaMid + '.mp3']), legacy: true },
      { tag: 'c400', param: withField(base, 'filename', ['C400' + mediaMid + '.m4a']), legacy: true },
      { tag: 'm800', param: withField(base, 'filename', ['M800' + mediaMid + '.mp3']), legacy: true },
    ];

    var codes = [];
    var needLogin = false;
    for (var i = 0; i < attempts.length; i++) {
      var result;
      try {
        result = await vkeyOnce(state, mid, attempts[i].param, attempts[i].legacy, false);
      } catch (e) {
        codes.push(attempts[i].tag + ':err');
        continue;
      }
      if (result.needLogin) {
        needLogin = true;
        codes.push(attempts[i].tag + ':1000');
        continue;
      }
      if (result.picked.purl) {
        var playable = await pickPlayableUrl(result.picked.purl, result.sips);
        if (playable) {
          log('qqmusic vkey ok via ' + attempts[i].tag);
          return { url: playable, headers: { Referer: SITE + '/' } };
        }
        codes.push(attempts[i].tag + ':cdn404');
        continue;
      }
      codes.push(attempts[i].tag + ':' + (result.picked.code || 0));
    }

    log(
      'qqmusic no purl mid=' +
        mid +
        ' mediaMid=' +
        mediaMid +
        ' uin=' +
        uin +
        ' guid=' +
        guid +
        ' codes=' +
        codes.join(',') +
        ' needLogin=' +
        needLogin +
        ' cookies=' +
        Object.keys(state.map).join(',')
    );
    if (needLogin && !state.uin) {
      throw new Error('还没登录：QQ音乐匿名一律不发播放地址，请先在源里登录（免费歌也要登录）');
    }
    if (needLogin) {
      throw new Error('登录态无效（接口要求登录）：请重新登录 QQ音乐后重试');
    }
    var code = 0;
    for (var c = 0; c < codes.length; c++) {
      var parts = codes[c].split(':');
      if (Number(parts[1])) code = Number(parts[1]);
    }
    var why = code ? '（错误码 ' + code + '）' : '';
    throw new Error('拿不到播放地址' + why + '：这首是付费/会员曲目，当前账号无权限');
  }

  // ---------------- 歌词（字幕） ----------------

  var LYRIC_API = 'https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg';
  var lyricCache = {};
  var lyricOrder = [];

  // 版权/制作信息行（词：… 录音室：… 母带工程师：…）当字幕是噪声，过滤掉。
  // 判据：冒号前是 12 字以内的角色短语，且含制作类关键词——避免误伤带冒号的歌词。
  var CREDIT_ROLE =
    /(作词|作曲|编曲|词|曲|制作|监制|监唱|出品|发行|录音|混音|母带|吉他|贝斯|鼓|和声|和音|弦乐|键盘|助理|统筹|企划|工程师|师|公司|工作室|团队|配唱|合唱|演唱|OP|SP)/;

  function isCreditLine(text) {
    var m = /^([^：:]{1,12})[：:]/.exec(text);
    return !!(m && CREDIT_ROLE.test(m[1]));
  }

  // LRC → [{start, end, text}]（毫秒）
  function parseLrc(lrc) {
    var lines = String(lrc || '').split(/\r?\n/);
    var offset = 0;
    var items = [];
    var tagRe = /^\[(\d+):(\d+)(?:[.:](\d+))?\](.*)$/;
    for (var i = 0; i < lines.length; i++) {
      var line = lines[i].trim();
      if (!line) continue;
      var off = /^\[offset:\s*(-?\d+)\]$/i.exec(line);
      if (off) {
        offset = Number(off[1]) || 0;
        continue;
      }
      var m = tagRe.exec(line);
      if (!m) continue; // [ti:]/[ar:]/[al:]/[by:] 等元信息
      var min = Number(m[1]) || 0;
      var sec = Number(m[2]) || 0;
      var frac = m[3] || '';
      var ms = frac.length === 3 ? Number(frac) : frac.length === 2 ? Number(frac) * 10 : frac.length === 1 ? Number(frac) * 100 : 0;
      var text = (m[4] || '').trim();
      if (!text || isCreditLine(text)) continue;
      // 首行常是「歌名 - 歌手 (英文名)」，不是歌词
      if (min === 0 && sec === 0 && ms === 0 && /\s-\s/.test(text)) continue;
      items.push({ start: Math.max(0, min * 60000 + sec * 1000 + ms + offset), text: text });
    }
    items.sort(function (a, b) {
      return a.start - b.start;
    });
    var out = [];
    for (var j = 0; j < items.length; j++) {
      var next = items[j + 1];
      var end = next ? next.start : items[j].start + 5000;
      if (end <= items[j].start) end = items[j].start + 1000;
      out.push({ start: items[j].start, end: end, text: items[j].text });
    }
    return out;
  }

  function cacheLyric(mid, cues) {
    lyricCache[mid] = cues;
    lyricOrder.push(mid);
    while (lyricOrder.length > 8) delete lyricCache[lyricOrder.shift()];
  }

  async function subtitles(params) {
    var p = params || {};
    var mid = String(p.songmid || p.chapterId || '');
    if (!mid) return [];
    if (lyricCache[mid]) return lyricCache[mid];
    var resp = await http.get(LYRIC_API, {
      params: { songmid: mid, format: 'json', nobase64: 1 },
      headers: { 'User-Agent': WEB_UA, Referer: SITE + '/' },
      timeoutMs: 15000,
    });
    var data = parseJson(resp.body);
    if (!data || Number(data.retcode) !== 0) {
      log('qqmusic lyric miss ' + mid + ': ' + String(resp.body || '').slice(0, 100));
      return [];
    }
    var lrc = data.lyric || '';
    if (!lrc) return [];
    var cues = parseLrc(lrc);
    if (cues.length) cacheLyric(mid, cues);
    return cues;
  }

  // ---------------- 注册 ----------------

  registerSource({
    id: 'qqmusic',

    // 手机优先：m.y.qq.com 上可以 QQ 快捷登录/账号密码；桌面页留给需要扫码的情况
    loginUrl: 'https://m.y.qq.com/',
    loginDesktop: false,
    loginAltUrl: 'https://y.qq.com/',

    async checkLogin() {
      var state = loginState();
      if (!state.uin) throw new Error('还没有登录 QQ音乐');
      // 搜索接口匿名返回空列表、登录后才有数据，用它当登录态探针。
      var list = await searchApi('周杰伦', 1, 1);
      if (!list.length) throw new Error('登录态无效或已过期，请重新登录');
      return 'uin ' + state.uin;
    },

    search: search,
    chapters: chapters,
    audio: audio,
    subtitles: subtitles,
  });
})();
