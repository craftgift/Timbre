#!/usr/bin/env node
'use strict';

// Trusted scripts only. node:vm emulates globals but is not a security boundary.
// node scripts/test_source.cjs samples/paged-source SDK [fixture.json]
// Fixture: {"GET https://example.org/books?q=SDK":{"status":200,"body":[]}}
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const object = value => value !== null && typeof value === 'object' && !Array.isArray(value);
const primitive = value => value === null || typeof value !== 'object';
const extras = item => Object.fromEntries(Object.entries(item).filter(([, v]) => primitive(v)));
const json = file => JSON.parse(fs.readFileSync(file, 'utf8'));

function field(item, ...names) {
  assert(object(item), '结果项必须是对象');
  for (const name of names) {
    const value = item[name];
    if (value != null && primitive(value) && String(value).trim()) return String(value);
  }
  throw new Error(`缺少 ${names.join('/')}`);
}

function offlineHttp(fixtures) {
  const request = method => async (url, options = {}) => {
    const target = new URL(url);
    for (const [k, v] of Object.entries(options.params || {})) target.searchParams.append(k, v);
    const response = fixtures[`${method} ${target.href}`];
    assert(object(response), `缺少 ${method} 离线响应，未发送网络请求`);
    const headers = {};
    for (const [k, v] of Object.entries(response.headers || {})) headers[k.toLowerCase()] = String(v);
    const body = typeof response.body === 'string' ? response.body : JSON.stringify(response.body);
    assert(typeof body === 'string', '离线响应缺少 body');
    return { status: response.status ?? 200, headers, body };
  };
  return { get: request('GET'), post: request('POST') };
}

function load(root, meta, fixtures) {
  const file = fs.realpathSync(path.resolve(root, meta.script));
  const relative = path.relative(root, file);
  assert(!path.isAbsolute(relative) && !relative.startsWith('..'), '脚本超出源目录');
  let source;
  vm.runInNewContext(fs.readFileSync(file, 'utf8'), {
    registerSource(value) {
      assert(!source, '重复调用 registerSource');
      source = value;
    },
    http: offlineHttp(fixtures), log() {}, sleep: async () => {},
    timestamp: () => Math.floor(Date.now() / 1000), timestampMs: Date.now,
    urlEncode: encodeURIComponent, urlDecode: decodeURIComponent,
  }, { filename: meta.script });
  assert(source && source.id === meta.id, 'registerSource id 与 manifest 不一致');
  return async (stage, params) => {
    assert(typeof source[stage] === 'function', `缺少 ${stage} 函数`);
    try {
      const result = await source[stage](params);
      assert(result !== undefined, '未返回结果');
      return JSON.parse(JSON.stringify(result));
    } catch (err) {
      throw new Error(`${stage} 调用失败，${err.message}`);
    }
  };
}

function audio(value) {
  const url = typeof value === 'string' ? value : field(value, 'url', 'audio_url', 'playUrl', 'play_url');
  assert(/^https?:\/\//.test(url) && new URL(url).hostname, 'audio 需要 HTTP(S) URL');
  if (value.headers === undefined) return;
  assert(object(value.headers), 'audio.headers 必须是对象');
  for (const [key, v] of Object.entries(value.headers)) {
    const k = key.trim();
    assert(k && k.length <= 128 && !/[\r\n:]/.test(k) && v != null && primitive(v) &&
      String(v) && String(v).length <= 8192 && !/[\r\n]/.test(v), 'audio.headers 含宿主会忽略的请求头');
  }
}

function subtitles(cues) {
  if (cues === null) return;
  assert(Array.isArray(cues), 'subtitles 需要数组或 null');
  for (const cue of cues) {
    assert(object(cue) && Number.isSafeInteger(cue.start) && typeof cue.text === 'string' &&
      cue.text.trim() && (cue.end == null || (Number.isSafeInteger(cue.end) && cue.end > cue.start)),
    'subtitles 需要毫秒时间和非空文本');
  }
}

async function sample(meta, invoke, keyword) {
  const caps = meta.capabilities ?? [];
  const paged = caps.includes('chapterPaging');
  const size = paged ? meta.chapterPagingOptions?.pageSize ?? 30 : 0;
  assert(!paged || (Number.isInteger(size) && size >= 1 && size <= 100), 'pageSize 范围为 1–100');
  const books = await invoke('search', { keyword, page: 1, limit: 30 });
  assert(Array.isArray(books) && books.length, 'search 没有可测试的结果，请调整关键词或离线响应');
  for (const book of books) {
    field(book, 'id');
    field(book, 'bookTitle', 'title');
  }
  const bookId = field(books[0], 'id');
  const params = { ...extras(books[0]), bookId, size };
  if (paged) delete params.cursor;
  const ids = new Set();
  let previous = -Infinity;
  const counts = { id: meta.id, pages: 0, chapters: 0, audio: 0, subtitles: 0, more: false };
  for (let page = 1; page <= 3; page++) {
    const result = await invoke('chapters', { ...params, page });
    let items = result;
    if (paged) {
      assert(object(result) && Array.isArray(result.items), 'chapters 分页需要对象和 items 数组');
      items = result.items;
      assert(items.length <= size, 'items 超过请求大小');
      assert(result.nextCursor == null || typeof result.nextCursor === 'string', 'nextCursor 应为字符串或 null');
      assert(result.isStream === undefined || typeof result.isStream === 'boolean', 'isStream 应为布尔值');
      counts.more = Boolean(result.nextCursor?.trim());
      params.cursor = result.nextCursor;
    }
    assert(Array.isArray(items) && (page > 1 || items.length), 'chapters 首批应为非空章节列表');
    counts.pages++;
    counts.chapters += items.length;
    for (const [index, item] of items.entries()) {
      const chapterId = field(item, 'chapter_id', 'id', 'trackId');
      field(item, 'title', 'name');
      const explicit = [item.order, item.index, item.episode_num].find(v => primitive(v) && /^[+-]?\d+$/.test(v));
      const order = explicit === undefined ? (page - 1) * size + index + 1 : Number(explicit);
      if (!paged || !result.isStream) {
        assert(!ids.has(chapterId), 'chapters 有重复章节 ID');
        if (paged) assert(order > previous, 'chapters 有限分页需要递增 order');
      }
      previous = order;
      ids.add(chapterId);
      if (index !== 0) continue;
      const base = { ...extras(item), bookId, chapterId };
      const supplement = !Object.hasOwn(item, 'order') && order > 0 ? { order } : {};
      audio(await invoke('audio', { ...base, ...supplement }));
      counts.audio++;
      if (caps.includes('subtitles')) {
        subtitles(await invoke('subtitles', base));
        counts.subtitles++;
      }
    }
    if (!counts.more) break;
  }
  return counts;
}

async function check(directory, keyword = 'SDK', fixtures = {}) {
  const root = fs.realpathSync(directory);
  const { sources } = json(path.join(root, 'manifest.json'));
  assert(Array.isArray(sources) && sources.length, 'manifest.sources 不能为空');
  const results = [];
  for (const meta of sources) {
    results.push(await sample(meta, load(root, meta, fixtures), keyword));
  }
  return results;
}

module.exports = { check };
if (require.main === module) {
  const [directory, keyword, fixture] = process.argv.slice(2);
  if (!directory) {
    console.error('用法 node scripts/test_source.cjs <可信源目录> [关键词] [fixture.json]');
    process.exitCode = 1;
  } else {
    process.exitCode = 1;
    Promise.resolve().then(() => check(directory, keyword, fixture ? json(fixture) : {})).then(results => {
      console.log('PASS 离线抽样（每源首本、最多三页、每页首章，未联网或播放）', results);
      process.exitCode = 0;
    }).catch(err => console.error('FAIL', err.message));
  }
}
