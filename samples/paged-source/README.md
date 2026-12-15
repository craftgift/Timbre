# 通用单首续取模板

这是与平台无关的源协议示例，默认每批一首、关闭预取。三个固定条目用于展示游标推进和结束判断；音频 URL 是占位符，实际使用请替换为自己的搜索、章节和音频接口。

将 `manifest.json` 和 `source.js` 放在 ZIP 根目录，改后缀为 `.jdr` 即可导入新版宿主。源声明 `chapterPaging` 并使用 `chapterPagingOptions` 配置加载策略，完整说明见 [../chapter-paging.md](../chapter-paging.md)。

可在仓库根目录运行 `node samples/paged-source/source.test.cjs` 验证单首、批量、结束游标和旧数组返回模式；这个测试不请求网络、不验证真实音频播放。
