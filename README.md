<div align="center">

<img src="artwork/public/timbre/timbre-icon-512.png" width="92" alt="提莫听书 Timbre 应用图标" />

# 提莫听书

**Timbre｜免费开源的听书 App · Android / iOS 双端**

它不催你开会员，只记得你听到第几秒。

[![version](https://img.shields.io/github/v/release/kxdebug/Timbre?style=flat-square&label=version&color=1d3a7a)](https://github.com/kxdebug/Timbre/releases/latest) [![license](https://img.shields.io/badge/license-GPL--3.0-1d3a7a?style=flat-square)](LICENSE.md) [![android](https://img.shields.io/badge/Android-9%2B-1d3a7a?style=flat-square)](https://kxdebug.github.io/Timbre/#download) [![downloads](https://img.shields.io/github/downloads/kxdebug/Timbre/total?style=flat-square&label=downloads&color=1d3a7a)](https://github.com/kxdebug/Timbre/releases) [![stars](https://img.shields.io/github/stars/kxdebug/Timbre?style=flat-square&label=stars&color=1d3a7a)](https://github.com/kxdebug/Timbre/stargazers)

<sub>本地书 · WebDAV / NAS · 夸克 / 百度 / 天翼网盘 · 播客 / RSS · .jdr 接口源 · 发现页　|　Android 9+ / iOS · GPL-3.0 · 简体中文 · 免费无内购</sub>

</div>

---

## 提莫听书是什么

提莫听书（Timbre）是一款为中文听书场景做的听书 App / 有声书播放器，覆盖 Android 与 iOS 双端，自由开源、免费、无内购。它按「一口气听几小时」设计：上千集、单本上千小时的长音频，扫描、切章、进度都不掉链子；息屏、锁屏、切后台照样连续播放，不会被系统掐断。手机上下载好的 MP3、M4B、FLAC 直接导入，NAS 和网盘上的有声书通过目录入口挂进书架，也可以导入 `.jdr` 接口源或订阅播客 / RSS。Timbre 5.0 还支持书架文件夹、拖拽与批量整理；不同来源的内容共用一个书架和各自的收听进度。不知道听什么的时候，往左滑一下书架就是发现页。

书库、播放进度、书签和缓存默认留在本机；开启 WebDAV 备份后，所选数据会写入你自己的服务器。无需 Timbre 账号；网盘、WebDAV、接口源和播客服务是否需要登录，取决于你使用的服务。

| 书从哪来 | 怎么用 | 什么时候用得上 |
| --- | --- | --- |
| 本地音频文件 | 导入音频文件夹，扫描后即可开播 | 已下载的有声书、自己整理的长音频 |
| WebDAV / NAS | 保存远程目录入口，浏览并按需播放 | 群晖、飞牛 fnOS、Alist 等家庭书库 |
| 夸克 / 百度 / 天翼网盘 | 登录对应网盘并添加音频目录 | 已存放在个人网盘的有声书 |
| 播客 / RSS | 搜索或订阅 RSS / Atom，可导入 OPML | 播客节目与持续更新的订阅 |
| 在线书源 / `.jdr` | 导入接口源包，搜索、追更和播放 | 想听的书不在自己的设备上 |

[5.0 功能介绍](https://kxdebug.github.io/Timbre/#sources) · [5.0 详细使用指南](https://kxdebug.github.io/Timbre/#guide) · [5.0 更新记录](https://kxdebug.github.io/Timbre/#changes) · [常见问题](https://kxdebug.github.io/Timbre/#faq) · [下载安装](https://kxdebug.github.io/Timbre/#download) · [接口源直链](https://cdn.jsdelivr.net/gh/kxdebug/Timbre@main/samples/Timbre.jdr) · [接口制作](samples/README.md)

## 长音频稳定性与息屏播放

这是它和一般播放器差别最大的地方。多数播放器是照着三分钟一首歌设计的：书一多，导入就抢存储带宽；切集时反复重建播放列表，进度跟着跳；屏幕一灭，后台服务被系统收走，回头还得自己找位置。提莫听书把这几件事当主线处理。

- **息屏不断播**：以媒体播放前台服务运行，持有唤醒锁，并可申请忽略电池优化；锁屏、切后台、连蓝牙耳机或 Android Auto 都继续播，通知栏与耳机按键直接控制，不必点亮屏幕。通知栏两侧的按钮默认是快退 / 快进，也可以在设置里换成上一集 / 下一集。
- **播放永远优先**：导入扫描、封面校验、在线缓存、后续章节预取共用一条 IO 通道，播放器一开始缓冲，这些后台任务立刻让路，声音起来后自动接着做。所以边导入边听，开播速度和没在导入时一样。
- **长书不卡、进度不跳**：章节自然排序、导入并发可控、播放列表只组装一次；上千集的书切集不卡顿、不丢位置，进度按秒落盘，进程被回收后仍回到原处。
- **网络不稳也不打断**：在线播放会按网络和服务器能力缓冲；在线书快听完一章时，可把后续普通音频章节预缓存到本机。章节缓存失败会写明原因；源站限流时会暂停一段时间再试，不会把错误页当成一集存下来。网盘与 WebDAV 目录需要网络访问，不提供在线书的整章离线缓存。

## 为长音频做的播放细节

**断点续播精确到秒**：每本书、每一集的位置都记得；暂停时自动回退几秒，接上刚才那半句话。倍速 0.5–3.5x、跳过静音、音量增益、章节导航、书签都在播放页里；蓝牙耳机、Android Auto、桌面小部件可以直接切集，通知栏在设置里打开后也能切。

**跳过片头片尾**：每本书单独设置。片头每集只跳一次，不会和暂停回退打架；暂停在片尾不会被强行切走；最后一集照常播完。这些细节是听了几百集之后才补上的。

**睡眠定时器**：支持固定时长、自定义分钟数或章节结束时停止，也能设在某个时间段开始播放时自动开启。定时长模式支持结束前淡出和摇动续时；自定义时长可以直接输入分钟数，下次打开还记得上次填写的值。

**书架顺手**：自然排序让「第 2 集」排在「第 10 集」前面；支持文件夹归类、批量移动与合并。长按书籍后继续拖动，可将书移入普通文件夹；书架右下角播放按钮短按播放 / 暂停，长按打开当前书的播放器页面。网盘 / WebDAV 目录是远程入口，不接收书籍拖入。

**封面自动就位**：音频文件夹里的图片优先于内嵌封面，WebDAV 上的 `cover.jpg`、`folder.png` 这类名字会被优先认出来；一张图都没有时按书名生成一张。手动指定的封面不会被自动覆盖。

## 发现页：不知道听什么的时候

书架向左滑就是发现页。它按你导入的接口源聚合推荐位——榜单、分类、完结、真人等，不同源有不同栏目，直接点进去就能开听，不用先想好书名再搜。长榜单滑到底会自动加载下一页，不止前 30 条。

发现页是可选功能：设置里关掉之后，书架只保留书库一页，左滑不会再切过去，底部提示也会一并隐藏。5.0 还可在发现页设置中调整 JDR / 播客来源顺序；展开播客来源后可调整分组顺序，已订阅节目详情页可切换单集正序 / 倒序。播客可搜索目录或通过 RSS / Atom、OPML 导入；导入订阅不会自动加入书架，需在节目详情中选择「加入书架」。

## 无障碍：为看不见屏幕的人做的

听书是少数「眼睛可以完全离开屏幕」的娱乐方式，但播放器本身往往默认你能看见。v3.7 起针对 TalkBack 用户补了一轮：

- **状态会念出来**：播放 / 暂停、切换章节、加载中都会主动播报，不用反复摸屏幕确认现在在干什么。
- **滑块有名字也有值**：进度条念「已播 1 分 23 秒，共 45 分钟」而不是百分比；倍速、跳过片头片尾、音量增益、预缓存章节数都会读出当前值。
- **进度条能按 30 秒跳**：TalkBack 的操作菜单里直接提供「快进 30 秒」「快退 30 秒」，不必用滑块一点点拖。
- **输入框自动聚焦**：自定义睡眠时长打开就能直接打字，不用先找输入框。

这些改动只在系统无障碍服务开启时生效，视觉界面没有任何变化。

## 本地有声书：格式与导入

支持 Android 原生能解的大部分格式：MP3、M4A / M4B、AAC、FLAC、OGG / OPUS、WAV、MKA / MKV、MP4、WebM、3GP，完整清单见 [SupportedAudioFormats.kt](core/data/api/src/main/kotlin/voice/core/data/SupportedAudioFormats.kt)。一集一个文件、按文件名排好是最省心的方式；导入时把整个文件夹选进来即可。

删除书籍默认只从书架移除，不会动你的音频文件——只有明确勾选「同时删除我的文件」才会真的删掉。

## 5.0 远程书库：网盘、WebDAV / NAS

**网盘目录**：支持夸克网盘、百度网盘和天翼云盘。在对应服务的官方网页完成登录，再把音频目录添加到书架；打开目录后点音频进入播放器，按需在线收听。每种网盘当前使用一个活跃账号，网盘目录需要联网，不提供在线书的整章离线缓存。

**WebDAV / NAS**：支持 HTTP / HTTPS 与 Basic、Digest 认证，可以先「测试连接」再保存服务器。5.0 采用目录入口流程：浏览到有声书目录后添加入口，回到书架逐层打开，点音频后生成当前文件夹的书目，再到播放器按播放；不会预先递归扫描整个远程库，播放体验取决于网络和服务器是否支持 Range 请求。

**书架备份与恢复**：在 WebDAV 的「备份与恢复」中，可按标签和书籍范围保存进度、书签、每本书的播放参数及相关书架文件夹，恢复前能预览时间、设备和来源状态，也能处理文件夹冲突。新备份不包含应用级设置、音频文件或网盘登录信息；旧备份中已有的应用设置可按需恢复。自动备份只是后台保存，换设备仍需手动选择恢复。备份文件只写入你自己的服务器，自签证书可按需信任。

## 播客 / RSS 与在线书源

播客可通过目录搜索，或从 RSS / Atom 链接、本地 XML / RSS、OPML 导入；订阅源可以分文件夹、批量管理和手动刷新。导入订阅不会自动把节目加入书架，需要从发现页或搜索结果进入节目详情后选择「加入书架」；已订阅节目详情页可切换单集正序 / 倒序。至少启用一个订阅后，播客来源才会出现在发现页和搜索中。

书不在设备上时，导入 `.jdr` 接口源包即可扩展：搜索、取章节、拿播放直链全部由播放器内置的 QuickJS 沙箱在手机上完成，请求从你自己的 IP 直连源站，不经任何中间服务器。沙箱备了 MD5 / SHA / AES / ChaCha20 / SM4 加密桥与 HTTP 桥，签名类、加密类接口也写得出来；一个包能装多个源，按源启停、随时更新卸载。

**导入现成的接口源合集**：在 App 内选「偏好设置 → 接口源 → JDR 接口源 → 从链接导入」，粘贴这条直链：

```
https://cdn.jsdelivr.net/gh/kxdebug/Timbre@main/samples/Timbre.jdr
```

部分源有请求频率限制，别反复切换。在线章节的时长若源站没给，播放后会自动探测修正；普通音频章节可以手动缓存或自动预缓存，HLS / m3u8、网盘和 WebDAV 目录不提供整章离线缓存。

**接口源登录（会员 / 已购内容）**：接口源可以声明自己的登录页。在「偏好设置 → 接口源」里，支持登录的源那一行会出现「登录」，点开在 App 内打开源站的真实登录页（可切换手机版 / 电脑版），你在页面上用自己的账号登录，App 不接触密码，只保存站点下发的会话 Cookie，之后这个源的搜索、章节、播放请求自动带上。Cookie 按源隔离，不共享给其他源，也不上传到任何服务器。会员内容能否播放取决于你账号本身的会员或购买状态；未登录时章节上会标出每集的价格。

**自动预缓存下一章**：v3.7.9 起，在线书的预加载从「提前拿播放地址」改成「把下一章整章下载到本机」，和手动缓存用同一套下载与校验。本章播到 70% 且剩不到 10 分钟时开始，默认往后缓存 1 章、最多 2 章；仅 Wi-Fi 默认关闭，自动预缓存最多占用 50 MB（可调 50~1000 MB），超出上限时自动清理最早的一半预缓存，你手动缓存的章节不会被自动删除。触发进度、章节数、间隔、空间上限和是否仅 Wi-Fi 都在「偏好设置 → 播放器设置」里调整，缓存面板也能单独「清理自动预缓存」。

**直播流（HLS）**：v3.7.5 起支持 m3u8 播放列表，包括 AES-128 加密流和需要 Referer / Cookie 的防盗链流，电台、电视直播类的接口源也能听。直播时播放页显示「直播中」，隐藏进度条和快进快退，也不记录播放位置。

想自己做一个源：[接口源开发套件](samples/README.md)里有空白模板、接口契约说明和打包脚本，按说明填好搜索、章节、播放直链三个函数就能打出一个 `.jdr` 包。做源过程中遇到接口格式的问题，可以到 [Issue](https://github.com/kxdebug/Timbre/issues/new?template=4-question.yml) 里问。

## 隐私：不联网也能听完一本书

无 Timbre 账号、无广告、无统计、无行为追踪 SDK。应用会每天最多一次检查版本并读取维护者公告；其余联网来自你主动使用的网盘、WebDAV、接口源或播客搜索与订阅。备份只在你选择 WebDAV 目录后写入你自己的服务器。请求失败会按功能提示或静默放弃，不会自动下载或安装应用。详见[隐私政策](PRIVACY.md)。

提供简体中文与英文界面，支持浅色 / 深色 / 跟随系统三种主题。

## 下载与安装

Android 端到 [GitHub Releases](https://github.com/kxdebug/Timbre/releases/latest) 下载最新签名 APK，Android 9（API 28）及以上直接安装，不需要应用商店。当前正式 Android 版本由 Release 实际资产为准；新旧版本同一签名，覆盖安装会保留书库、进度与设置。应用启动后会静默检查更新，只提示、不自动下载。

iOS 端请查看具体 Release 是否提供文件名含 `unsigned` 的 IPA；若有，需要自行签名后安装。iOS 版独立发版，版本号和功能可能落后于 Android，本页 5.0 功能说明以 Android 版为准。

[下载 Android 最新版 APK](https://github.com/kxdebug/Timbre/releases/latest) · [全部版本](https://github.com/kxdebug/Timbre/releases) · [安装说明](https://kxdebug.github.io/Timbre/#download)

## 常见问题

**提莫听书支持哪些音频格式？** MP3、M4B / M4A、FLAC、OGG、OPUS、WAV 等常见格式基本都行；完整列表见 [SupportedAudioFormats.kt](core/data/api/src/main/kotlin/voice/core/data/SupportedAudioFormats.kt)（Android 端）。

**息屏之后会断播吗？** 不会。播放跑在媒体播放前台服务上并持有唤醒锁，锁屏、切到后台、连蓝牙耳机都继续播；如果系统仍在杀后台，可在设置里允许忽略电池优化。

**上千集的书会卡吗？** 章节按自然排序，导入、封面校验和缓存会在播放器缓冲时让路，播放列表只组装一次。边导入边听也能顺滑切集，进度不会跳。

**能听 NAS 或网盘上的有声书吗？** 能。WebDAV / NAS 先添加目录入口，打开到具体文件夹后点音频即可按需播放；夸克、百度、天翼网盘需要在对应官方页面登录，再添加音频目录。远程目录播放需要网络，不支持在线书整章离线缓存。

**在线书会偷偷用流量预下载吗？** 自动预缓存默认允许移动数据（可在播放器设置里开启「仅 Wi-Fi 自动缓存」）；用移动数据手动缓存时，也会先弹窗问你是否继续。HLS / m3u8、网盘和 WebDAV 目录不提供整章缓存。

**通知栏能直接切上一集 / 下一集吗？** 能。在「偏好设置 → 播放器设置」最底部打开「通知栏上一集/下一集切换章节」；默认关闭，通知栏保持快退 / 快进。

**发现页会自己联网拉推荐吗？** 只用你已导入的接口源，不会额外请求别的地方；不想要可以在设置里关掉。

**看不见屏幕能用吗？** 开着 TalkBack 就能完整操作播放：播放暂停、切章、拖动进度、快进快退 30 秒都有语音反馈，具体见上面的[无障碍](#无障碍为看不见屏幕的人做的)一节。

**要登录或者开会员吗？** 不需要 Timbre 账号，也没有会员和内购。连接网盘时，需要在对应服务的官方页面登录你自己的账号；WebDAV、接口源或播客服务是否需要凭据，取决于服务本身。

**和 Voice 是什么关系？** 提莫听书基于 [Voice](https://github.com/PaulWoitaschek/Voice)（GPLv3）二次开发，在中文化之外加了 WebDAV 远程书库、`.jdr` 接口源、在线章节预缓存、HLS 直播流、发现页、无障碍支持、跳过片头片尾、自动封面、应用内更新等。详见[关于页](docs/about.md)。

更多问题看[官网常见问题](https://kxdebug.github.io/Timbre/#faq)，或直接提 [Issue](https://github.com/kxdebug/Timbre/issues)（附上设备、系统版本、App 版本和复现步骤，会快很多）。

## 从源码构建

```bash
./gradlew :app:assembleFreeDebug
```

Debug 包可直接安装（Android 端）。Release 签名、包名覆盖与提交规范见 [CONTRIBUTING.md](CONTRIBUTING.md)。free 分支不含 Firebase 与任何统计依赖，无云端服务。

## 关于与许可

提莫听书基于 [Voice](https://github.com/PaulWoitaschek/Voice)（GPLv3）二次开发，播放内核、书库模型与整体架构都建立在 Voice 之上。感谢原作者 [Paul Woitaschek](https://github.com/PaulWoitaschek) 与所有上游贡献者。项目由个人在业余时间维护，欢迎 Issue 与 PR。

[GNU GPLv3](LICENSE.md) © Voice 原作者及提莫听书贡献者

## 免责声明

**提莫听书是纯粹的播放器客户端**，自身不提供、不存储、不分发、不托管任何音频、文字、影视内容，也不运营任何内容服务、不设立内容索引、不提供下载站点。

软件能播放的内容全部来自以下途径，均由使用者自行提供或选择：

1. **本地文件**——你自己设备上已有的音频文件；
2. **WebDAV / NAS 与网盘**——你自己搭建、有权访问或登录的远程服务；
3. **`.jdr` 接口源与播客 / RSS**——由第三方或你本人编写、导入、订阅的配置和内容。

项目维护者不参与上述内容的制作、审核、上传与分发，对接口源指向的内容不知情、不控制、不背书，也未从中获取任何收益。

**关于项目提供的示例接口源**：仓库与文档中附带的 `.jdr` 文件是接口格式示例，用于演示「如何请求某个站点、如何解析返回结果」，不含任何音频文件，也不是内容库。实际播放时，音频流由对应站点直接送达你的设备，本项目不存储、不转码、不代理、不分发。项目与示例源均为公益性质：不收费、无广告、无会员、无任何商业收益。若权利人认为某个示例源指向的内容侵犯其权益，可通过 [Issue](https://github.com/kxdebug/Timbre/issues) 联系我们，我们会立即停止提供该源。

使用本软件即表示你理解并同意：

- 你对所访问、播放的内容拥有合法权利，或已取得权利人许可；
- 通过示例接口源访问内容前，已自行确认该内容的权利状态；
- 你的使用行为符合所在国家或地区的法律法规；
- 不将本软件用于侵犯著作权、传播违法信息或其他违法用途。

本项目仅供学习、研究与个人使用，**不得用于任何商业用途**。软件按 GPL-3.0 许可「按原样」提供，不附带任何明示或暗示的担保；因使用或无法使用本软件而产生的任何直接或间接损失及法律责任，由使用者自行承担。

若权利人认为**本项目本身**（不含第三方提供的内容）侵犯其合法权益，请通过 [Issue](https://github.com/kxdebug/Timbre/issues) 与我们联系，我们会及时处理。

---

Timbre (提莫听书) is a free, open-source audiobook player for Android and iOS: local MP3 / M4B / FLAC files, WebDAV / NAS and personal cloud-drive libraries, custom `.jdr` interface sources, and podcast / RSS subscriptions in one shelf. Timbre 5.0 for Android adds shelf folders, drag-and-drop organization and Discover-source sorting. Built for long listens — thousands of chapters, uninterrupted playback with the screen off, second-accurate resume. No Timbre account, no ads, no tracking. [Releases](https://github.com/kxdebug/Timbre/releases/latest).

<!-- filler-pr-95 -->

<!-- filler-pr-96 -->

<!-- filler-pr-97 -->

<!-- filler-pr-98 -->

<!-- filler-pr-99 -->

<!-- filler-pr-100 -->
