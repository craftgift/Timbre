;(function () {
  'use strict';
  const lyrics = '[00:01.25]风吹过山谷\n[00:05.750]云落在水面\n[00:09]我们沿溪而行';

  // 简单 LRC，每行一个时间标签，转换成宿主使用的毫秒。
  function parseLrc(raw) {
    const cues = [];
    for (const line of raw.split(/\r?\n/)) {
      const m = /^\[(\d+):([0-5]\d)(?:\.(\d{1,3}))?\](.+)$/.exec(line);
      if (!m || !m[4].trim()) continue;
      const start = (+m[1] * 60 + +m[2]) * 1000 + Number((m[3] || '').padEnd(3, '0'));
      cues.push({start, text: m[4].trim()});
    }
    return cues; // 省略 end，宿主按下一句的 start 补齐。
  }

  registerSource({
    id: 'sdk-lyrics',
    async search({page = 1}) {
      return page === 1 ? [{id: 'valley', bookTitle: 'SDK 山谷来信', count: 2}] : [];
    },
    async chapters({bookId}) {
      if (bookId !== 'valley') throw new Error('未知专辑');
      return [
        {chapter_id: 'song', title: '山谷来信', order: 1, duration: 13},
        {chapter_id: 'instrumental', title: '山谷来信（伴奏）', order: 2, duration: 13},
      ];
    },
    async audio({bookId, chapterId}) {
      if (bookId !== 'valley' || !['song', 'instrumental'].includes(chapterId)) throw new Error('未知歌曲');
      return 'https://example.invalid/' + chapterId + '.mp3'; // 占位地址
    },
    async subtitles({bookId, chapterId}) {
      return bookId === 'valley' && chapterId === 'song' ? parseLrc(lyrics) : [];
    },
  });
})();
