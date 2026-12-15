registerSource({
  id: 'sdk-stories',
  async search({page = 1}) {
    return page === 1 ? [{id: 'forest', bookTitle: 'SDK 森林故事', count: 1}] : [];
  },
  async chapters({bookId}) {
    if (bookId !== 'forest') throw new Error('未知故事集');
    return [{chapter_id: 'fox', title: '小狐狸的雨伞', order: 1, duration: 156}];
  },
  async audio({bookId, chapterId}) {
    if (bookId !== 'forest' || chapterId !== 'fox') throw new Error('未知故事');
    return 'https://example.invalid/fox.mp3'; // 占位地址
  },
});
