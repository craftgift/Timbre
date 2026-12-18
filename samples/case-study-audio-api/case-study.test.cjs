const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

let source;
vm.runInNewContext(fs.readFileSync(path.join(__dirname, 'source.js'), 'utf8'), {
  registerSource(value) { source = value; },
});

(async () => {
  const manifest = JSON.parse(fs.readFileSync(path.join(__dirname, 'manifest.json'), 'utf8'));
  assert.equal(manifest.sources[0].id, source.id);
  const results = await source.search({ keyword: '示例', page: 1, limit: 20 });
  assert.equal(results.length, 2);
  assert.equal(results[0].bookTitle, '示例有声书·上');
  const chapters = await source.chapters({ bookId: results[0].id, page: 1, size: 0 });
  assert.equal(chapters.map(c => c.chapter_id).join(','), 'ch-1,ch-2');
  assert.equal(chapters[1].order, 2);
  const audio = await source.audio({ bookId: results[0].id, chapterId: chapters[0].chapter_id });
  assert.equal(audio.url, 'https://cdn.example.com/audio/ch-1.mp3');
  await assert.rejects(source.chapters({ bookId: 'nope', page: 1, size: 0 }));
  console.log('Case-study audio API sample: PASS');
})().catch(error => { console.error(error); process.exitCode = 1; });
