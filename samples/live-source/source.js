registerSource({
  id: 'sdk-live',
  async search({page = 1}) {
    return page === 1 ? [{id: 'radio', bookTitle: 'SDK 山间电台', count: 1}] : [];
  },
  async chapters({bookId}) {
    if (bookId !== 'radio') throw new Error('未知电台');
    return [{chapter_id: 'on-air', title: '山间电台直播', order: 1, duration: 0}];
  },
  async audio({bookId, chapterId}) {
    if (bookId !== 'radio' || chapterId !== 'on-air') throw new Error('未知频道');
    return {url: 'https://example.invalid/radio/live.m3u8'}; // 替换为直播清单地址
  },
});
