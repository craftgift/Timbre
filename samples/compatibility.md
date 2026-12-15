# 接口源兼容性速查

下表对应当前仓库的宿主实现。各能力首次支持的 App 版本尚未核实。`manifest.version` 标记接口包版本，不能据此推断最低 App 版本。

| 能力 | `sources[]` 中的声明 | 脚本与宿主的约定 |
| --- | --- | --- |
| 搜索、完整章节、播放 | 省略 `capabilities` 时默认 `search`、`chapters`、`audio` | `chapters` 收到 `page=1, size=0`，返回完整数组。 |
| 分页专辑 | 在上述数组中追加 `chapterPaging` | `size` 为 1–100，返回含 `items` 的对象。首批无 `cursor`，后续传回上一批的 `nextCursor`。 |
| 按需逐首加载 | `chapterPaging` 加同级 `chapterPagingOptions`，设 `pageSize=1, prefetchDistance=0` | 每批最多一首，关闭预取。省略配置时默认每批 30 条、预取距离 5。 |
| 持续推荐流 | `chapterPaging` | 分页结果可设 `isStream: true`，用非空 `nextCursor` 表示还有下一批。点播歌曲仍填写真实时长。 |
| 单曲信息 | 无需额外能力 | 章节返回 `artist`（或 `anchor`）、`cover` 和以秒计的 `duration`。搜索结果的 `bookImage` 用于专辑。 |
| 字幕与歌词 | 追加 `subtitles` | 实现 `subtitles`，时间以毫秒计。无字幕可返回 `[]` 或 `null`。 |
| 登录 | 追加 `login` | 实现 `loginUrl` 与 `checkLogin`。 |
| 发现页推荐 | 配置 `recommenders` 或 `recommenderConfig` | 外置配置替换内联列表。推荐位的 `pageSize` 与章节分页独立。 |

显式填写 `capabilities` 时要写全所需能力。当前宿主只接受表中的六个能力名。`artist`、`cover`、`isStream` 等字段放进能力数组会导致导入失败。

## 给旧宿主提供兼容包

遇到“含未知能力”时，宿主在脚本执行前就会拒绝导入。若目标版本不识别 `chapterPaging`，兼容包应移除该能力和 `chapterPagingOptions`，同时让脚本在 `size=0` 时返回完整数组。无法一次列完的无限流应明确标注需要分页支持。

发布时记录实测的 App 版本、接口包版本、导入结果和已验证的播放模式。分页源至少验证首批、续取和重启恢复。详见[分页协议](chapter-paging.md)和[常见问题](troubleshooting.md)。
