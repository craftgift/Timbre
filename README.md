# 提莫听书 · iOS 5.2.0 测试版

本分支从 [kxdebug/Timbre 的 iOS 工程](https://github.com/kxdebug/Timbre/tree/7548b9f07c22cb4c917321ae647a76e3ebcd6e2d) 继续开发，以 Android 5.2.0 的接口协议和交互为参照。Android 保留在 main。这里的 5.2.0 只标识此 fork 的测试版本。

## 安装与升级

在 [Actions](https://github.com/craftgift/Timbre/actions) 中打开 Timbre_b 分支最近一次成功的 Build unsigned IPA 任务，在 Artifacts 中下载并解压。IPA 需要自行签名，最低版本为 iOS 16，支持 iPhone 和 iPad。工程保留 com.timbre.ios。升级前请备份 Documents 目录和收听进度，使用原有的签名身份和应用标识。不要为了覆盖安装而先删除旧 App。

## 试用路径

| 功能 | 入口与行为 |
| --- | --- |
| 接口源 | 偏好设置 → 接口源。兼容原有数组格式和 chapterPaging、subtitles、login 能力。支持登录的源可打开独立网页，核对域名后登录并点击完成。仅使用可信来源。重新导入或卸载扩展会清除该包的登录状态。 |
| 音乐与直播 | 单曲可显示歌手和封面。支持字幕的源可左滑封面查看歌词，点选歌词跳转。直播使用 AVPlayer 播放，隐藏进度和快进快退。 |
| 播放模式 | 播放页顶栏切换顺序、随机和列表循环，每本书分别记忆。顺序播放可在列表末尾取下一批，按源配置提前续取。分页游标只在内存中保存。 |
| 更新章节 | 长按分页书目 → 更新章节。听书源更新保留现有列表与进度，音乐源更新替换为最新首页，可能移除过期章节的书签。 |
| 单集收藏 | 播放页轻点文件夹收藏，长按选择保存位置。可选本机文件夹或已配置的 WebDAV 服务器和已有子目录。普通音频以单独文件保存，可用的封面和歌词分别保存为 JPG 和 LRC。同名时添加序号。直播和 HLS 播放列表不导出。 |
| 播客 | 书架顶部文件夹 → 播客与 RSS。可搜索节目、粘贴地址或导入 RSS、Atom、OPML。节目详情可倒序、刷新、加入书架。订阅与书架独立。 |
| 整理书架 | 书架顶部文件夹 → 书架文件夹与批量整理。选择多本书移动，长按文件夹合并，左滑解散。可拖入书架顶部普通文件夹。 |
| WebDAV | 在偏好设置添加服务器后，从书架顶部文件夹选择服务器，固定目录。点文件按当前目录创建书目。 |

## 范围和验证

- 仍需要在真机上验证后台连续播放、蓝牙和锁屏、实际站点登录、文件提供器授权、NAS 权限与旧版覆盖升级。示例接口中的 example.invalid 是占位地址。
- Android 的网盘直连、桌面小组件、跨设备备份的全部字段及平台专属功能尚未完整迁移。播客分组、书架文件夹和播放模式保存在本机。WebDAV 沿用当前 iOS 工程的认证支持。分页按 120 条滚动，保留当前章节和含书签的历史记录时可能超出此数。
- 安装包保留在本仓库 Actions 构建产物中，不自动发布 Release。源码构建使用 XcodeGen，完整命令见 [.github/workflows/build-ipa.yml](.github/workflows/build-ipa.yml)。本地验证样例在 [Tools/MediaTests.swift](Tools/MediaTests.swift)。

## 来源与许可

原项目 [Timbre](https://github.com/kxdebug/Timbre) 基于 Voice。沿用 [GPLv3](LICENSE.md)。应用不提供音频内容，使用者应有权访问、播放和保存所选内容。
