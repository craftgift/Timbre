;(function () {
  'use strict';

  // 替换为自己的接口结果；此处用三个固定条目演示游标，不依赖任何音乐平台。
  var tracks = [
    {id: 'track-1', title: '第一首', url: 'https://example.com/track-1.mp3'},
    {id: 'track-2', title: '第二首', url: 'https://example.com/track-2.mp3'},
    {id: 'track-3', title: '第三首', url: 'https://example.com/track-3.mp3'},
  ];

  registerSource({
    id: 'paged-demo',
    async search() {
      return [{id: 'demo', bookTitle: '单首续取示例', count: tracks.length}];
    },
    async chapters(params) {
      if (params.bookId !== 'demo') throw new Error('未知专辑');
      var offset = params.cursor == null ? 0 : Number(params.cursor);
      if (!Number.isInteger(offset) || offset < 0 || offset > tracks.length) {
        throw new Error('无效游标');
      }
      var size = params.size === 0 ? tracks.length : params.size;
      if (!Number.isInteger(size) || size < 1 || size > 100) throw new Error('无效批量大小');
      var items = tracks.slice(offset, offset + size).map(function (track, index) {
        return {chapter_id: track.id, title: track.title, order: offset + index + 1};
      });
      if (params.size === 0) return items; // 可选旧宿主兼容入口
      var next = offset + items.length;
      return {items: items, nextCursor: next < tracks.length ? String(next) : null};
    },
    async audio(params) {
      var track = tracks.find(function (item) { return item.id === params.chapterId; });
      if (!track) throw new Error('未知歌曲');
      return track.url;
    },
  });
})();
