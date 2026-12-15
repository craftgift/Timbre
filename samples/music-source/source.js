;(function () {
  'use strict';
  // 图片和音频均为占位地址。接入时替换为自己的媒体服务。
  const base = 'https://example.invalid/music/';
  const album = {id: 'coast', bookTitle: 'SDK 海岸歌单', bookAnchor: '海岸合辑', bookImage: base + 'album.jpg'};
  const tracks = [
    {chapter_id: 'dawn', title: '破晓', artist: '晨星', duration: 182},
    {chapter_id: 'tide', title: '潮声', artist: '蓝湾', duration: 205},
  ];

  registerSource({
    id: 'sdk-music',
    async search({keyword = '', page = 1}) {
      const match = album.bookTitle.toLowerCase().includes(keyword.trim().toLowerCase());
      return page === 1 && match ? [{...album, count: tracks.length}] : [];
    },
    async chapters({bookId}) {
      if (bookId !== album.id) throw new Error('未知歌单');
      return tracks.map((track, i) => ({...track, order: i + 1, cover: base + track.chapter_id + '.jpg'}));
    },
    async audio({bookId, chapterId}) {
      if (bookId !== album.id || !tracks.some(t => t.chapter_id === chapterId)) throw new Error('未知歌曲');
      return base + chapterId + '.mp3';
    },
  });
})();
