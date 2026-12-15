# 接口源字段速查

主脚本通过 `registerSource({id, search, chapters, audio})` 注册一次。`id` 必须匹配清单中的源 ID。各阶段接收一个参数对象，返回可序列化的结果。接口请求失败时抛出带具体原因的错误。

| 阶段 | 宿主参数 | 返回值 |
| --- | --- | --- |
| `search` | `keyword, page, limit` | 搜索结果数组 |
| 推荐入口 | `groupId, page, limit` | 同搜索。将函数挂在推荐脚本的 `globalThis` 上 |
| `chapters` | `bookId, page, size`，分页续取增加 `cursor` | 完整数组或分页对象 |
| `audio` | `bookId, chapterId` | HTTP(S) 地址字符串，或含 `url` 和可选 `headers` 的对象 |
| `subtitles` | `bookId, chapterId` | 字幕数组，无字幕时返回 `[]` 或 `null` |

## 字段和别名

优先使用第一列的名称。ID 建议用稳定的字符串，避免长数字丢失精度。

| 标准名 | 别名 | 含义 |
| --- | --- | --- |
| 搜索 `id` | 无 | 必填，传给 `bookId` |
| `bookTitle` | `title` | 必填，书名或歌单名 |
| `bookAnchor` | `author, teller` | 作者、主播 |
| `bookImage` | `cover` | 整本书或歌单封面 |
| `bookDesc` | `intro, description` | 简介 |
| `count` | `trackCount, total` | 总集数，默认 0 |
| 章节 `chapter_id` | `id, trackId` | 必填，传给 `chapterId` |
| `title` | `name` | 必填，章节或歌曲名 |
| `order` | `index, episode_num` | 整数。缺省按页偏移加本页序号，序号从 1 开始 |
| `duration` | `durationSeconds` | 秒，默认 0。点播请填实际时长 |
| `artist` | `anchor` | 当前章节演播者或歌手 |
| `cover` | 无 | 当前单曲封面 |
| 音频 `url` | `audio_url, playUrl, play_url` | 播放地址 |

`headers` 为键值对象，推荐使用字符串值。宿主忽略空名称、空值、带换行的头、含冒号的名称、超过 128 字符的名称和超过 8192 字符的值。字幕条目用 `{start, end, text}`，时间单位为毫秒，`end` 可省略。参见[歌词示例](lyrics-source/)。

## 完整列表和分页

默认传 `page=1, size=0`，返回所有章节。声明 `chapterPaging` 后，返回形如 `{"items":[],"nextCursor":null,"isStream":false}` 的对象。首批应有可播放条目。每页最多返回 `size` 条，非空字符串游标表示继续，空白、缺省或 null 表示终止。`isStream` 为可选布尔值。详见[章节分页](chapter-paging.md)。

搜索或推荐结果的顶层基本值传给章节，章节的顶层基本值传给音频与字幕，宿主基础字段优先。嵌套对象和数组不透传。章节附加字段仅在进程内缓存 200 条，重启或淘汰后应凭稳定 ID 恢复。`audio` 缺少 `order` 时宿主可补正数集号。请单独验证未命中缓存时的行为。
