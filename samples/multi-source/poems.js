registerSource({
  id: 'sdk-poems',
  async search({page = 1}) {
    return page === 1 ? [{id: 'seasons', bookTitle: 'SDK 四季诗选', count: 1}] : [];
  },
  async chapters({bookId}) {
    if (bookId !== 'seasons') throw new Error('未知诗集');
    return [{chapter_id: 'spring', title: '春日', order: 1, duration: 58}];
  },
  async audio({bookId, chapterId}) {
    if (bookId !== 'seasons' || chapterId !== 'spring') throw new Error('未知诗歌');
    return 'https://example.invalid/spring.mp3'; // 占位地址
  },
});
