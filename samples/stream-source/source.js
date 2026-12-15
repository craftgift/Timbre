;(function () {
  'use strict';
  registerSource({
    id: 'sdk-stream',
    async search({page = 1}) {
      return page === 1 ? [{id: 'mix', bookTitle: 'SDK 随听推荐'}] : [];
    },
    async chapters({bookId, cursor = '0', size}) {
      if (bookId !== 'mix') throw new Error('未知推荐流');
      const offset = Number(cursor);
      if (!Number.isSafeInteger(offset) || offset < 0) throw new Error('无效游标');
      if (!Number.isInteger(size) || size < 0 || size > 100) throw new Error('无效批量大小');
      // 仅靠游标恢复位置，脚本重新加载后仍能续取。旧协议只提供前三条预览。
      const items = Array.from({length: size || 3}, (_, i) => {
        const n = offset + i + 1;
        return {chapter_id: 'mix-' + n, title: '随听第 ' + n + ' 首', order: n, duration: 180};
      });
      if (size === 0) return items;
      return {items, nextCursor: String(offset + items.length), isStream: true};
    },
    async audio({bookId, chapterId}) {
      if (bookId !== 'mix' || !/^mix-[1-9]\d*$/.test(chapterId)) throw new Error('未知歌曲');
      return 'https://example.invalid/' + chapterId + '.mp3'; // 占位地址
    },
  });
})();
