# 通用章节分页与按需续取

此协议适用于所有 `.jdr` 接口源，与站点和音频平台无关。源继续实现 `chapters` 和 `audio`；宿主负责游标、续取、播放列表同步和窗口裁剪。

在 `manifest.json` 的 `sources[]` 内声明能力与策略：

```json
{
  "id": "my-source",
  "name": "我的源",
  "script": "source.js",
  "capabilities": ["search", "chapters", "chapterPaging", "audio"],
  "chapterPagingOptions": {"pageSize": 1, "prefetchDistance": 0}
}
```

| 配置 | 范围与默认值 | 行为 |
| --- | --- | --- |
| `pageSize` | 整数 1–100，默认 30 | 首批和后续请求的条目上限；源可以少返回 |
| `prefetchDistance` | 整数 0–100，默认 5 | 剩余条目不超过此数时预取；0 关闭播放期间的预取，仅在播完或手动下一集时续取 |

`1/0` 用于单首按需推荐；`20/3` 可用于分页专辑；省略配置沿用 `30/5`。这是每个源的配置，不需要修改 App 或为各平台编写宿主分支。只想减少条目数但仍希望提前准备下一首，可以使用 `1/1`。为保留当前章和全部新条目，宿主将有效预取距离限制为 `min(prefetchDistance, 119 - pageSize)`；大批次会更接近尾部再加载，不会因窗口容量不足丢弃尚未播放的新章。

宿主调用：

```js
// page 从 1 开始；首批不带 cursor；后续原样传回上一批 nextCursor。
async chapters(params) { // {bookId, page, size, cursor?, ...搜索附加字段}
  var response = await http.get('https://api.example.com/chapters', {
    params: {id: params.bookId, limit: params.size, cursor: params.cursor || ''},
    timeoutMs: 15000,
  });
  if (response.status !== 200) throw new Error('章节请求失败: ' + response.status);
  var data = JSON.parse(response.body);
  return {
    items: data.items.map(function (item) {
      return {chapter_id: String(item.id), title: item.title, order: item.position};
    }),
    nextCursor: data.nextCursor == null ? null : String(data.nextCursor),
    isStream: false,
  };
}
```

每批 `items` 不得超过请求的 `size`。章节附加字段仍传给 `audio`，搜索附加字段仍传给 `chapters`。`nextCursor` 必须是字符串或 null，缺省、空字符串或 null 均表示结束。请求失败应抛错，宿主保留当前章和游标以供重试；不要把网络错误伪装成结束。

首页为空会报可重试错误；后续空批可以带下一游标，宿主继续尝试后续批次。有限列表使用递增绝对 `order` 和稳定 ID；省略 `order` 时按页号及请求大小补齐。推荐流可返回 `isStream: true`，允许每批位置重新计数，但章节 ID 仍须稳定且能区分不同歌曲。歌曲列表属于点播；`duration` 应填写真实时长，不能因为来自电台推荐就把每首歌都当成无时长直播。

单首按需模式下，播放开始时只加载第一首；顺序播放结束后续取并播放下一首，手动下一集也会触发续取。暂停时手动下一集保留暂停状态。关闭预取可能在切歌时等待网络；需要减少等待可启用预取。源返回结束游标后停止请求。

播放窗口最多保留 120 章，裁剪保留当前章；这不意味着每次请求 120 章。章节选择、随机和循环作用于当前已加载窗口；如需严格的无限流逐首续取，应使用顺序模式。游标当前只在进程内保存，重启后重新从首批构建：有限列表通过绝对 `order` 跳过已知历史页，可能需逐批追赶；推荐流可继续产生新推荐。刷新保留当前窗口和游标。

未声明 `chapterPaging` 的旧源继续返回完整章节数组，接收 `size=0`，无需修改。如果同一包要兼容旧宿主，脚本可以在 `params.size === 0` 时返回完整数组，新分页能力需新版宿主支持。

不依赖网络、可执行测试的最小模板见 [paged-source/](paged-source/)。QQ 音乐只是使用此协议的一个示例，细节见 [qqmusic/chapter-paging.md](qqmusic/chapter-paging.md)。
