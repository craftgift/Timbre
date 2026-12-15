const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

let source;
vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'source.js'), 'utf8'), {
  registerSource(value) { source = value; },
});

(async () => {
  const options = JSON.parse(fs.readFileSync(path.join(__dirname, 'manifest.json'), 'utf8')).sources[0].chapterPagingOptions;
  assert.equal(options.pageSize, 1);
  assert.equal(options.prefetchDistance, 0);
  let cursor;
  const ids = [];
  for (let page = 1; page <= 3; page++) {
    const result = await source.chapters({bookId: 'demo', page, size: options.pageSize, cursor});
    assert.equal(result.items.length, 1);
    assert.equal(result.items[0].order, page);
    ids.push(result.items[0].chapter_id);
    cursor = result.nextCursor;
    assert.equal(cursor, page < 3 ? String(page) : null);
  }
  assert.deepEqual(ids, ['track-1', 'track-2', 'track-3']);
  const batch = await source.chapters({bookId: 'demo', page: 1, size: 2});
  assert.equal(batch.items.length, 2);
  assert.equal(batch.nextCursor, '2');
  const legacy = await source.chapters({bookId: 'demo', page: 1, size: 0});
  assert.equal(legacy.length, 3);
  await assert.rejects(source.chapters({bookId: 'demo', page: 1, size: 1, cursor: 'invalid'}));
  assert.equal(await source.audio({chapterId: ids[1]}), 'https://example.com/track-2.mp3');
  console.log('Generic chapter paging sample: PASS');
})().catch(error => { console.error(error); process.exitCode = 1; });
