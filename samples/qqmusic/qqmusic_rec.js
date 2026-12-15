// QQ音乐发现页：官网「热门」里这 8 个电台，目录来自 window.__INITIAL_DATA__（匿名可读）。
;(function () {
  'use strict';

  var SITE = 'https://y.qq.com';
  var WEB_UA =
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'Chrome/126.0.0.0 Safari/537.36';

  // 与官网热门频道的前 8 个保持一致
  var PICKS = [99, 101, 567, 686, 673, 270, 127, 167];

  var cache = null;
  var cacheAt = 0;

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

  async function stations() {
    if (cache && Date.now() - cacheAt < 10 * 60 * 1000) return cache;
    var resp = await http.get(SITE + '/n/ryqq_v2/radio', {
      headers: { 'User-Agent': WEB_UA, Referer: SITE + '/' },
      timeoutMs: 20000,
    });
    var data = jsonAfter(String(resp.body || ''), 'window.__INITIAL_DATA__');
    var byId = {};
    var cats = (data && data.radio_list) || [];
    for (var c = 0; c < cats.length; c++) {
      var list = cats[c].list || [];
      for (var i = 0; i < list.length; i++) {
        if (list[i] && list[i].id) byId[String(list[i].id)] = list[i];
      }
    }
    if (!Object.keys(byId).length) throw new Error('没有解析到电台目录: HTTP ' + resp.status);
    cache = byId;
    cacheAt = Date.now();
    return byId;
  }

  async function pickRadios(params) {
    if (Number(params && params.page) > 1) return [];
    var byId = await stations();
    var out = [];
    for (var i = 0; i < PICKS.length; i++) {
      var id = String(PICKS[i]);
      var it = byId[id];
      out.push({
        id: 'radio:' + id,
        bookTitle: (it && it.title) || ('电台 ' + id),
        bookImage: httpsify(it && it.pic_url),
        bookAnchor: it && it.listenNumStr ? it.listenNumStr + '人在听' : '',
        bookDesc: (it && it.listenDesc) || '',
        count: 0,
        radioId: id,
      });
    }
    return out;
  }

  globalThis.__rec_qq_radios = pickRadios;
})();
