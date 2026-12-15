# 隐私政策 / Privacy Policy

**最后更新：2026-12-12**

Timbre（以下简称"本应用"）是一款**自由开源**的有声书播放器（GPLv3），基于开源项目 [Voice](https://github.com/PaulWoitaschek/Voice) 二次开发。完整源代码公开于：
https://github.com/kxdebug/Timbre

## 我们的承诺

**本应用不运营 Timbre 账号、广告或行为追踪服务，也不向维护者的统计服务发送个人信息。** 使用网盘、WebDAV、接口源或播客时，应用会按你发起的操作连接相应服务；相关网络行为见下文。

- ❌ 无需注册 Timbre 账号
- ❌ 没有广告
- ❌ 没有内置统计、分析或行为追踪 SDK（如 Firebase / 友盟 / 广点通等）
- ❌ 不获取精确位置，不读取通讯录、短信、通话记录
- ✅ 书库、播放进度、书签和缓存默认保存在本机；启用 WebDAV 备份后，所选书籍数据会写入你指定的服务器

## 本应用使用的权限及用途

| 权限 | 用途 |
|---|---|
| 网络访问（Internet） | 检查更新和公告，以及你主动使用的远程书库、网盘、接口源和播客功能 |
| 读取音频文件 / 存储 | 扫描并播放你设备上的有声书文件，这是本应用的核心功能 |
| 通知 | 播放时显示媒体控制通知（暂停 / 快进等） |
| 前台服务（媒体播放） | 保证音频在后台持续播放 |
| 唤醒锁（Wake Lock） | 播放时防止设备休眠导致播放中断 |
| 蓝牙 | 支持蓝牙耳机 / Android Auto 的媒体控制 |

这些权限用于实现对应功能。使用网络来源或备份时的连接行为见下文。

## 联网行为

应用会联网检查更新并读取维护者公告；检查更新每天最多一次，公告在启动时读取。相关请求不包含 Timbre 账号（应用没有此类账号）或广告追踪标识，不会自动下载或安装应用。

你使用远程功能时，应用会向你选择或配置的服务发出相应请求：

- **WebDAV / NAS**：浏览远程目录、读取或播放音频，以及按你选择的范围上传或恢复备份时，连接到你配置的服务器。新备份包含所选书籍的收听进度、书签、每本书的播放参数和相关书架文件夹；不包含音频文件、网盘登录信息或应用级设置。旧备份若包含应用设置，可按需恢复。备份写入你指定的 WebDAV 目录。
- **网盘**：登录和浏览夸克、百度或天翼云盘时，连接对应网盘服务；访问受保护内容需要向服务提供必要的登录授权信息。网盘登录凭据保存在本设备。
- **接口源（.jdr）**：接口脚本按其实现访问对应站点，以搜索内容、读取章节或取得播放地址；请求由设备直接发往相关服务。
- **播客 / RSS**：使用播客目录搜索、订阅刷新或导入远程 RSS / Atom 地址时，会访问对应目录或订阅服务器。本地 XML / RSS 文件导入不需要为导入动作访问订阅服务器。

这些请求是实现相应远程功能所必需的，第三方服务会按其自身隐私政策处理收到的请求。Timbre 不提供账号托管或音频中转服务；网盘、WebDAV、接口源和播客服务的可用性及其数据处理规则由相应服务决定。网络失败时，应用按具体功能提示错误或停止请求，不会自动下载或安装应用。

## 数据存储与备份

书库信息、播放位置、书签和缓存默认保存在本应用的私有目录中。网盘登录凭据保存在本设备。使用 WebDAV 备份时，应用会将你选择的书籍数据写入你指定的远程目录；新备份不包含音频文件、网盘登录信息或应用级设置。若恢复的旧备份含有应用设置，可以按需选择恢复。

**接口源（.jdr）登录**：当某个接口源提供登录入口时，登录在你与对应站点之间完成 —— 页面向站点提交账号密码，本应用不读取、不保存密码，只在登录完成后保存该站点下发的会话 Cookie，供这个接口源自己的请求使用。Cookie 按接口源隔离存放在本应用私有目录，不会共享给其他接口源，也不会经过本项目的任何服务器，也不进入 WebDAV 备份。退出登录或卸载应用即清除。

卸载应用会删除本机私有目录中的应用数据；不会自动删除你主动保存到 WebDAV 的备份。Android 系统自带的自动备份可能还会按你自己的 Google / 厂商账号设置备份应用数据，该过程由操作系统控制。

## 儿童隐私

本应用不以 13 岁以下儿童为目标用户，也不主动建立儿童个人信息档案。使用网盘、播客等第三方服务时，相关请求会由服务提供方按其隐私政策处理；儿童应在监护人指导下使用这些服务。

## 隐私政策变更

如本政策更新，会在源代码仓库中公布。请通过以下地址查看历史版本：
https://github.com/kxdebug/Timbre/blob/main/PRIVACY.md

## 联系我们

如对本政策或应用有任何疑问，请在 GitHub 提交 Issue：
https://github.com/kxdebug/Timbre/issues

---

## English Summary

Timbre is a free and open-source (GPLv3) audiobook player, based on the
[Voice](https://github.com/PaulWoitaschek/Voice) project.

- **No Timbre account, ads, or analytics / tracking SDKs.**
- Library information, playback positions, bookmarks, and cached audio are stored locally by default. If you enable WebDAV backup, selected book data is written to the server you choose.
- When you use remote features, the app connects to the relevant service: WebDAV / NAS for browsing, playback, or backup; cloud-drive providers for sign-in and files; `.jdr` sources for their implemented requests; and podcast directories or RSS / Atom servers for search and subscriptions.
- New WebDAV backups include selected books' progress, bookmarks, per-book playback settings, and related shelf folders. They do not include audio files, cloud-drive credentials, or app-level settings; older backups that already contain app settings can be restored selectively.
- The app checks for updates (at most once per day) and reads maintainer announcements. It never automatically downloads or installs an app update.
- Third-party services handle requests according to their own privacy policies. Uninstalling removes local app data but does not delete backups you saved on your WebDAV server.

Source code: https://github.com/kxdebug/Timbre
Questions: open an issue at https://github.com/kxdebug/Timbre/issues
