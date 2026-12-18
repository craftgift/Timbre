// 匿名案例：授权音频 API 的完整流程（搜索 → 详情 → 章节 → 播放地址）。
// 域名为占位符；本地 mock 数据可离线跑通。接入真实服务时：
// - 只使用服务方公开授权的 API，按服务方文档生成签名/令牌；
// - 登录态由宿主托管注入，脚本不读取、不拼接 Cookie；
// - 不绕过付费墙、访问控制或任何技术措施。见 ../LEGAL_AND_PRIVACY.md。
;(function () {
  'use strict';
  var BASE = 'https://api.example.com/v1';

  // 本地 mock：无网络/离线测试时使用，内容为虚构示例。
  var MOCK = {
    books: [
      { id: 'book-1', title: '示例有声书·上', anchor: '示例演播者', count: 2 },
      { id: 'book-2', title: '示例有声书·下', anchor: '示例演播者', count: 1 }
    ],
    chapters: {
      'book-1': [
        { chapter_id: 'ch-1', title: '第一章', order: 1, duration: 600 },
        { chapter_id: 'ch-2', title: '第二章', order: 2, duration: 620 }
      ],
      'book-2': [{ chapter_id: 'ch-3', title: '终章', order: 1, duration: 540 }]
    }
  };

  function signedParams(params) {
    // 签名按服务方文档生成（算法、密钥来源以授权文档为准），此处仅占位。
    return params;
  }

  async function apiGet(path, params) {
    if (typeof http === 'undefined' || !http || typeof http.get !== 'function') return null;
    var res = await http.get(BASE + path, { params: signedParams(params || {}), timeoutMs: 10000 });
    if (res.status < 200 || res.status >= 300) throw new Error('接口 HTTP ' + res.status);
    return JSON.parse(res.body);
  }

  async function detail(bookId) {
    var data = await apiGet('/books/' + encodeURIComponent(bookId));
    if (data) return data;
    var found = MOCK.books.filter(function (b) { return b.id === bookId; })[0];
    if (!found) throw new Error('未找到该书');
    return found;
  }

  registerSource({
    id: 'casestudy',
    async search(params) {
      var kw = String((params && params.keyword) || '');
      var data = await apiGet('/search', { q: kw, page: (params && params.page) || 1 });
      var list = data && data.items ? data.items : MOCK.books.filter(function (b) {
        return !kw || b.title.indexOf(kw) >= 0;
      });
      return list.map(function (b) {
        return { id: String(b.id), bookTitle: b.title, bookAnchor: b.anchor || '', count: b.count || 0 };
      });
    },
    async chapters(params) {
      var book = await detail(String(params.bookId));
      var data = await apiGet('/books/' + encodeURIComponent(book.id) + '/chapters');
      var list = data && data.items ? data.items : (MOCK.chapters[book.id] || []);
      return list.map(function (c, i) {
        return {
          chapter_id: String(c.chapter_id), title: c.title,
          order: c.order || i + 1, duration: c.duration || 0
        };
      });
    },
    async audio(params) {
      var data = await apiGet('/play', { bookId: params.bookId, chapterId: params.chapterId });
      if (data && data.url) return { url: data.url };
      // mock 播放地址（占位），真实接入返回服务方授权的播放地址。
      return { url: 'https://cdn.example.com/audio/' + encodeURIComponent(String(params.chapterId)) + '.mp3' };
    }
  });
})();
