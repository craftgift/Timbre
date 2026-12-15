'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const { check } = require('./test_source.cjs');

function makeSource(t, methods, options = {}) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'timbre-source-'));
  t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const meta = { id: 'demo', name: 'Demo', script: 'source.js', ...options };
  fs.writeFileSync(path.join(dir, 'manifest.json'), JSON.stringify({ sources: [meta] }));
  fs.writeFileSync(path.join(dir, 'source.js'), `registerSource({
    id: 'demo',
    search() { return [{ id: 'b', title: 'Book', cursor: 'old', size: 99, page: 2, tag: true, nested: {} }] },
    chapters() { return [{ chapter_id: 'c', title: 'Chapter' }] },
    audio() { return 'https://example.org/c' },
    ${methods}
  })`);
  return dir;
}

test('legacy size=0, HTTP fixtures, aliases, primitives and subtitle parameters', async t => {
  const dir = makeSource(t, `
    async search(p) {
      if (p.limit !== 30 || p.page !== 1 || typeof fetch !== 'undefined') throw Error('search');
      const r = await http.get('https://example.org/s', {params:{q:p.keyword}});
      if (r.headers['x-result'] !== 'ok') throw Error('headers');
      return JSON.parse(r.body);
    },
    chapters(p) {
      if (p.bookId !== '42' || p.size !== 0 || p.page !== 1 || !p.tag || 'nested' in p) throw Error('params');
      return [{trackId: 9, name:'test', episode_num:7, tags:[], num:0, chapterId:'bad'}];
    },
    audio(p) {
      if (p.chapterId !== '9' || p.order !== 7 || p.num !== 0 || 'tags' in p) throw Error('params');
      return {play_url:'https://example.org/audio', headers:{Referer:'https://example.org'}};
    },
    subtitles(p) {
      if ('order' in p || p.num !== 0) throw Error('params');
      return [{start:0, text:'line'}];
    }`, { capabilities: ['subtitles'] });
  await assert.rejects(check(dir), /缺少 GET/);
  const result = await check(dir, 'SDK', {
    'GET https://example.org/s?q=SDK': {headers:{'X-Result':'ok'}, body:[
      {id:42, bookTitle:'test', tag:true, bookId:'other', page:3, size:20, nested:{}}
    ]},
  });
  assert.equal(result[0].subtitles, 1);
});

test('paged size, cursor, empty continuation and default order', async t => {
  const dir = makeSource(t, `
    chapters(p) {
      if (!p.tag || p.nested || p.size !== 1 || (p.page === 1 ? 'cursor' in p : p.cursor !== 'c'+p.page)) throw Error('params');
      return {items:p.page === 2 ? [] : [{id:p.page,title:'ok'}], nextCursor:p.page < 3 ? 'c'+(p.page+1) : null};
    },
    audio(p) {
      if (String(p.order) !== p.chapterId) throw Error('order');
      return 'http://example.org/audio';
    }`, { capabilities:['chapterPaging'], chapterPagingOptions:{pageSize:1,prefetchDistance:0} });
  assert.deepEqual(await check(dir), [{id:'demo', pages:3, chapters:2, audio:2, subtitles:0, more:false}]);
});

test('stream paging stops at three samples and retains explicit order', async t => {
  const dir = makeSource(t, `
    chapters(p) {
      if (p.size !== 30) throw Error('size');
      return {items:[{id:p.page,title:'ok',order:'1'}],isStream:true,nextCursor:String(p.page+1)};
    },
    audio(p) {
      if (p.order !== '1') throw Error('order');
      return 'https://example.org/audio';
    },
    subtitles() { return null }`, { capabilities:['chapterPaging','subtitles'] });
  assert.deepEqual(await check(dir), [{id:'demo', pages:3, chapters:3, audio:3, subtitles:3, more:true}]);
});

for (const [methods, expected, paged] of [
  ["id:'other'", /registerSource/],
  ['chapters(){ return [] }', /items/, true],
  ['chapters(){ return {items:[{},{}]} }', /超过/, true],
  ['chapters(){ return {items:[], nextCursor:1} }', /nextCursor/, true],
  ['chapters(){ return {items:[], isStream:null} }', /isStream/, true],
  ["chapters(){ return {items:[{id:1,title:'x'}],nextCursor:'2'} }", /重复章节/, true],
  ["audio(){ return 'file:///bad' }", /HTTP/],
  ["audio(){ return {url:'https://example.org/a',headers:[]} }", /headers/],
  ["subtitles(){ return [{start:4,end:1,text:'x'}] }", /毫秒/],
]) {
  test(`reject ${expected}`, async t => {
    const dir = makeSource(t, methods, {
      capabilities: paged ? ['chapterPaging'] : ['subtitles'], chapterPagingOptions:{pageSize:1},
    });
    await assert.rejects(check(dir), expected);
  });
}
