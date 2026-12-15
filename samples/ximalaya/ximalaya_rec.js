// 喜马拉雅发现页推荐脚本：不注册源，只向 globalThis 挂推荐函数。
// 配置见同目录 ximalaya_rec.json；点击后走主源 ximalaya.js 的 chapters/audio。
;(function () {
  'use strict';

  var WEB = 'https://www.ximalaya.com';
  var WEB_UA =
    'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) ' +
    'Chrome/126.0.0.0 Safari/537.36';

  var HEADERS = {
    'User-Agent': WEB_UA,
    Referer: 'https://www.ximalaya.com/',
    Accept: 'application/json',
  };

  function httpsify(url) {
    var s = String(url || '').trim();
    if (!s) return '';
    if (s.indexOf('//') === 0) return 'https:' + s;
    if (s.indexOf('http://') === 0) return 'https://' + s.substring(7);
    return s;
  }

  function toBook(album) {
    var id = String(album.albumId || '');
    var title = album.albumTitle || album.title || '';
    if (!id || !title) return null;
    return {
      id: id,
      bookTitle: title,
      bookImage: httpsify(album.albumCoverPath || album.coverPath || ''),
      bookAnchor: album.albumUserNickName || album.anchorName || '',
      bookDesc: album.intro || '',
      count: Number(album.albumTrackCount || album.trackCount || 0),
      albumId: id,
    };
  }

  function mapAll(list) {
    var out = [];
    for (var i = 0; i < (list || []).length; i++) {
      var book = toBook(list[i]);
      if (book) out.push(book);
    }
    return out;
  }

  // 猜你喜欢：服务端只给一页（50 条左右），第 2 页起返回空让宿主停止翻页。
  globalThis.__rec_xmly_guess = async function (params) {
    var p = params || {};
    if (Number(p.page || 1) > 1) return [];
    var resp = await http.get(WEB + '/revision/explore/guessYouLike', {
      headers: HEADERS,
      timeoutMs: 15000,
    });
    if (resp.status !== 200) throw new Error('猜你喜欢请求失败: HTTP ' + resp.status);
    var data = JSON.parse(resp.body);
    var list = (data && data.data && data.data.recommendInfoList) || [];
    return mapAll(list);
  };

  // 频道最热：pageNum / perPage 为服务端真实参数（page 无效）。
  function categoryRecommender(category) {
    return async function (params) {
      var p = params || {};
      var page = Math.max(1, Number(p.page || 1));
      var limit = Math.max(1, Math.min(50, Number(p.limit || 50)));
      var resp = await http.get(WEB + '/revision/category/queryCategoryPageAlbums', {
        params: {
          category: category,
          subcategory: '',
          meta: '',
          sort: 0,
          pageNum: page,
          perPage: limit,
        },
        headers: HEADERS,
        timeoutMs: 15000,
      });
      if (resp.status !== 200) throw new Error('频道专辑请求失败: HTTP ' + resp.status);
      var data = JSON.parse(resp.body);
      var list = (data && data.data && data.data.albums) || [];
      return mapAll(list);
    };
  }

  globalThis.__rec_xmly_youshengshu = categoryRecommender('youshengshu');
  globalThis.__rec_xmly_xiangsheng = categoryRecommender('xiangsheng');
  globalThis.__rec_xmly_ertong = categoryRecommender('ertong');
  globalThis.__rec_xmly_lishi = categoryRecommender('lishi');
  globalThis.__rec_xmly_renwen = categoryRecommender('renwen');
  globalThis.__rec_xmly_jiankang = categoryRecommender('jiankang');
})();
