# release 目录

这个目录存放准备发布的 APK，GitHub Actions 会自动把它上传到 Release。

## 发布流程

1. 修改 `app/build.gradle.kts` 的 `versionCode` 和 `versionName`
2. 编译：`./gradlew assembleDebug`
3. 在项目根目录运行辅助脚本（推荐）：

   ```powershell
   powershell -ExecutionPolicy Bypass -File scripts/prepare-release.ps1
   ```

   脚本会自动：
   - 把 `app/build/outputs/apk/debug/app-debug.apk` 复制成
     `release/Translator_android-v<版本号>-debug.apk`
   - 同步更新 `update.json` 的 `versionCode`、`versionName`、`apkUrl`、`mirrors`

4. 提交并推送到 `main`：

   ```bash
   git add app/build.gradle.kts update.json release
   git commit -m "release v<版本号>"
   git push origin main
   ```

5. GitHub Actions 检测到 `main` 更新后：
   - 如果该版本的 Release 还不存在，并且 APK 与 `update.json` 校验通过 → 自动创建 Release 并上传 APK
   - 已经存在则跳过

> APK 使用本机 debug 签名，必须保持同一签名才能覆盖安装；因此不要把发布流程改成在 CI 里重新编译。换电脑编译时需要沿用同一个 keystore，或者继续使用已提交的 APK。
