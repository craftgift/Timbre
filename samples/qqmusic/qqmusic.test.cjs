const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const test = require('node:test');
let source;
const requests = [];
const context = {
  registerSource(value) { source = value; },
  log() {},
  http: {
    async post(url, options) {
      const req = options.json.req;
      requests.push(req);
      const song = { mid: 'song', name: 'Track', file: { media_mid: 'media' }, interval: 180,
        singer: [{ name: 'Singer' }], album: { mid: 'record' } };
      let data;
      if (req.module === 'music.radioProxy.MbTrackRadioSvr') data = { tracks: [song] };
      else if (req.module === 'pf.radiosvr') data = { track_list: [song] };
      else data = { songInfoList: [song] };
      return { status: 200, body: JSON.stringify({ code: 0, req: { data } }) };
    },
  },
};
vm.runInNewContext(fs.readFileSync(`${__dirname}/qqmusic.js`, 'utf8'), context);
test('QQ chapter paging and legacy contract', async () => {
  const first = await source.chapters({ bookId: 'radio:1', page: 1, size: 30 });
  assert.equal(requests.length, 2, 'a radio page must use exactly one batch');
  assert.equal(first.items.length, 1, 'duplicate tracks within a batch are removed');
  assert.equal(first.nextCursor, '2');
  assert.equal(first.isStream, true);
  const next = await source.chapters({ bookId: 'radio:1', page: 2, size: 30, cursor: '2' });
  assert.equal(requests.length, 4);
  assert.equal(next.items[0].order, 31);
  await source.chapters({ bookId: 'top:26', page: 3, size: 30, cursor: '3' });
  assert.equal(requests.at(-1).param.offset, 60);
  assert.equal(requests.at(-1).param.num, 30);
  const single = await source.chapters({ bookId: 'song', page: 1, size: 30 });
  assert.equal(single.items.length, 1);
  assert.equal(single.nextCursor, null);
  const legacy = await source.chapters({ bookId: 'song', page: 1, size: 0 });
  assert.equal(Array.isArray(legacy), true);
});

test('chapter artwork belongs to the song, including in a radio or chart', async () => {
  const cover = 'https://y.gtimg.cn/music/photo_new/T002R300x300M000record.jpg';
  for (const bookId of ['radio:1', 'top:26']) {
    const page = await source.chapters({ bookId, bookImage: 'station.jpg', page: 1, size: 1 });
    assert.equal(page.items[0].cover, cover);
    assert.equal(page.items[0].anchor, 'Singer');
  }
  const [single] = await source.chapters({ bookId: 'song', bookAnchor: 'Singer', bookImage: cover, size: 0 });
  assert.equal(single.cover, cover);
  assert.equal(single.anchor, 'Singer');
});

test('top continuation and rank use raw rows before filtering', async t => {
  const row = { mid: 'valid', name: 'Track' };
  t.mock.method(context.http, 'post', async (_, options) => {
    const rows = options.json.req.param.offset === 2 ? [{}, row] : [row];
    return { status: 200, body: JSON.stringify({ code: 0, req: { data: { songInfoList: rows } } }) };
  });
  const page = await source.chapters({ bookId: 'top:26', page: 2, size: 2, cursor: '2' });
  assert.equal(page.nextCursor, '3');
  assert.equal(page.items.length, 1);
  assert.equal(page.items[0].order, 4);
  const last = await source.chapters({ bookId: 'top:26', page: 3, size: 2, cursor: '3' });
  assert.equal(last.nextCursor, null);
});

test('radio rejects a failed pair but keeps a working fallback and valid empty pages', async t => {
  const params = { bookId: 'radio:1', page: 2, size: 1, cursor: '2' };
  const post = context.http.post;
  let fallback = false;
  t.mock.method(context.http, 'post', async (url, options) => {
    if (!fallback || options.json.req.module !== 'pf.radiosvr') throw new Error('offline');
    return post(url, options);
  });
  await assert.rejects(source.chapters(params));
  fallback = true;
  assert.equal((await source.chapters(params)).items[0].chapter_id, 'song');
  context.http.post.mock.mockImplementation(async () => ({ status: 200, body: '{"code":0,"req":{"data":{}}}' }));
  const empty = await source.chapters(params);
  assert.equal(empty.items.length, 0);
  assert.equal(empty.nextCursor, '3');
});
