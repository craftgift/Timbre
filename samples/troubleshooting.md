# 接口源常见问题

## 先确定失败发生在哪一步

在项目根目录使用 Python 3.9+ 检查源目录，再打包并检查实际准备导入的文件。以下示例使用离线分页模板。

```sh
python scripts/validate_jdr.py samples/paged-source
python scripts/pack_jdr.py samples/paged-source paged-check.jdr
python scripts/validate_jdr.py paged-check.jdr
```

打包失败时先处理报错。输出路径可能仍保留上一版包。静态检查通过后，在目标 App 中分别测试导入、搜索、章节和播放，记录第一个失败的步骤。

## 根据症状定位

| 症状 | 优先检查 |
| --- | --- |
| 包内缺少文件 | ZIP 根层应有 `manifest.json`。核对每项脚本和外置推荐配置的相对路径、大小写及 `/` 分隔符。打包工具按引用收集文件。 |
| 含未知能力 | 对照[兼容性表](compatibility.md)检查能力名和目标宿主。单曲字段、分页选项和推荐配置都不属于能力名。 |
| 已导入但源无法使用 | 确认该源已启用，脚本实际执行的 `registerSource` 的 `id` 与 `sources[].id` 相同。静态检查无法确认动态注册结果。 |
| 搜索有结果，章节却为空 | 查看传入的 `bookId` 和 `size`。`size=0` 表示完整列表，避免用 `slice(0, 0)` 截掉所有章节。 |
| 只加载第一批或报分页格式错误 | 检查 `chapterPaging` 和[分页返回格式](chapter-paging.md)。`items` 数量不能超过请求的 `size`。数字游标需转字符串，结束时返回 `null`。`isStream` 应使用布尔值。 |
| 重启后或长列表中的早期歌曲无法播放 | 不传自定义字段，单独用稳定的 `bookId`、`chapterId` 重试 `audio`。必要时重新查询元数据。章节附加字段仅缓存在进程内，嵌套对象和数组不会透传。 |
| 返回直链却播不出 | 检查 HTTP(S) 地址有效期和 `audio.headers`。授权测试中携带实际播放请求头做小范围 GET，及时停止读取。HLS 清单用 GET 确认正文以 `#EXTM3U` 开头。仅凭 HEAD 失败无法判断能否播放。 |
| 单曲封面或歌手不随歌曲变化 | 比较两首歌的章节 `cover` 和 `artist`，确认没有只填搜索结果的 `bookImage` 和 `bookAnchor`。 |
| 推荐位缺失 | 外置配置会替换内联列表。检查外置 `recommenders` 是否非空、每个槽位是否指定或继承 `script`，以及 `entry` 是否对应脚本全局函数。 |

反馈问题时附上 App 版本、包版本、源 ID 和最小复现步骤。分享日志前移除个人信息、认证请求头和带签名的完整播放地址。更多字段说明见[开发指南](extension-dev-guide.md)。
