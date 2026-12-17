# GitHub Actions 原始打包方式备份

本目录保存改造前的原始 GitHub Actions 工作流，供需要完全恢复旧工作流时使用：

- `release.yml`：原始 Release 工作流（手动填写 versionName / versionCode / releaseNotes，构建并发布）
- `build.yml`：原始 Build（仅构建，不发布）工作流

GitHub Actions 只会识别 `.github/workflows/` 下的工作流，本备份目录不会被触发。

改造后的 `.github/workflows/release.yml` 与 `build.yml` 新增了 `packaging` 选项，默认 `original`，行为与备份的原始工作流一致：

- `original`：等价于原始流程（`-Pvoice.compressDex=false`，AGP 默认不压缩 dex）
- `compressed-dex`：启用 `packaging.dex.useLegacyPackaging=true`（`-Pvoice.compressDex=true`），压缩 APK 内的 `classes.dex`

本地复现两种打包方式：

```bash
# 原版打包方式
./gradlew assembleFreeRelease -Pvoice.versionName=3.7.5 -Pvoice.versionCode=100

# 压缩 dex 打包方式
./gradlew assembleFreeRelease -Pvoice.versionName=3.7.5 -Pvoice.versionCode=100 -Pvoice.compressDex=true
```
