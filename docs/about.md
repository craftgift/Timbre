# 关于 Timbre

Timbre 是开源项目 [Voice](https://github.com/PaulWoitaschek/Voice) 的二次开发版本。

感谢 [Paul Woitaschek](https://github.com/PaulWoitaschek) 与 Voice 项目的所有贡献者——Timbre 的播放内核、书库模型与整体架构都建立在 Voice 之上。没有这个优秀的开源项目，就没有 Timbre。

## Timbre 在 Voice 基础上做了什么

- **全量中文化**：界面与文案完整中文本地化。
- **跳过片头片尾**：每本书独立的进集跳片头、片尾自动切集。
- **文件夹封面**：文件夹里有图片就自动做封面，多张随机、多格式支持、占位封面可被自动替换。
- **WebDAV 远程书库**：把 NAS 上的有声书挂进书架，支持仅文件名快速导入，书架、进度、设置与书签可备份到自己的 WebDAV 目录。
- **.jdr 接口源**：导入接口源包在线搜书，脚本在手机本地的沙箱里执行；支持 HLS 直播流。
- **在线缓存与自动预缓存**：在线书可以手动缓存，也会在播放时把下一章整章下载到本机，默认允许移动数据、有 50 MB 空间上限。
- **发现页**：书架左滑，按已导入的接口源聚合推荐位。
- **无障碍**：为 TalkBack 用户补齐状态播报、滑块读值和 30 秒快进快退。
- **应用内更新**：后台静默检查新版本，弹窗一键前往下载。
- **更省心的删除**：移出书架默认不删音频文件。
- **导入不再卡播放**：导入分析对播放让路，边导入边听也能秒切章节。

## 许可

Timbre 与 Voice 一样采用 [GPLv3](license.md) 许可证开源，欢迎在遵守许可的前提下使用、修改与分发。

## 链接

- 仓库：<https://github.com/kxdebug/Timbre>
- 问题反馈：<https://github.com/kxdebug/Timbre/issues>
- 下载：<https://github.com/kxdebug/Timbre/releases/latest>
- 上游项目：<https://github.com/PaulWoitaschek/Voice>
