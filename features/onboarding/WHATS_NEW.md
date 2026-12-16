# 新版功能介绍页：每次发版只换 3 张图 + 1 份文案

页面是资源驱动的，发新版本时**不需要改任何 Kotlin 代码**。

## 1. 换三张插画（对应第 1 / 2 / 3 页）

覆盖下面三个文件即可，文件名保持不变：

- `src/main/res/drawable/whats_new_1.xml`（或换成 `whats_new_1.png` / `whats_new_1.webp`，换格式时删掉旧文件）
- `src/main/res/drawable/whats_new_2.*`
- `src/main/res/drawable/whats_new_3.*`

推荐比例约 320:220，透明背景；页面顶部是深蓝渐变，插画里的白色/浅色元素效果最好。

## 2. 改文案

- 中文：`src/main/res/raw-zh-rCN/whats_new.json`
- 英文：`src/main/res/raw/whats_new.json`

每个页面一个对象，固定 3 页：

```json
{
  "pages": [
    {
      "tag": "页面小标签",
      "title": "标题",
      "lead": "一句话说明",
      "items": [
        { "icon": "music", "title": "要点标题", "desc": "要点说明" },
        { "icon": "radio", "title": "…", "desc": "…" },
        { "icon": "stream", "title": "…", "desc": "…" }
      ],
      "note": "底部小字"
    }
  ]
}
```

`icon` 可选值（固定小图标，不用每次换）：`music`、`radio`、`stream`、`key`、`check`、`shield`、`folder`、`mode`、`widget`（写错会回退为 `check`）。

## 3. 版本记录（无需改动）

是否显示由安装包的 `lastUpdateTime` 判断（`WhatsNewSeenInstallStore`），每次全新安装、覆盖安装、升级都会显示一次，与 `versionName` / `versionCode` 是否变化无关；点最后一页「开始使用」后记录本次安装时间戳，同一安装再打开不再重复显示。

## 4. 校验

```bash
./gradlew :features:onboarding:testDebugUnitTest
```

`WhatsNewScreensTest` 会检查 JSON 能解析、3 页、每页 3 条、插画 3 张各不相同，以及中文资源能加载。
