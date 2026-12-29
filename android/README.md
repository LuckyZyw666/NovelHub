# NovelHub Android 1.0.0-alpha01

支持 ARM64 手机，最低 Android 8.0（API 26），目标 API 35。需要支持现代 JavaScript 和 HTML dialog 的 Android System WebView。

[NovelHub v1.1.0](https://github.com/LuckyZyw666/NovelHub/releases/tag/v1.1.0) 提供已通过真机测试的签名包 `NovelHub-1.0.0-alpha01-arm64-v8a.apk`。本次直接发布测试通过的文件，Android 系统中显示的应用版本为 1.0.0-alpha01。

## 构建

在仓库根目录运行，使用 Python 3.10+、JDK 17、Android SDK Platform 35、Build Tools 35.0.0。设置 ANDROID_HOME 或在 android/local.properties 指定 sdk.dir。Gradle Wrapper 固定为 8.10.2。

```powershell
python android/core.py
.\android\gradlew.bat -p android :other-engine:test :app:lintRelease :app:assembleDebug :app:assembleRelease
```

调试包位于 `android/app/build/outputs/apk/debug/app-debug.apk`。Release 启用 R8 和资源收缩。签名前的 APK 位于 `android/app/build/outputs/apk/release/app-release-unsigned.apk`。调试签名和发布签名不同，请勿直接覆盖安装不同签名的包。卸载前先导出需要保留的书籍。

macOS 和 Linux 可在仓库根目录执行以下命令，生成可与正式版并存的 ARM64 测试包。

```sh
./android/build-debug.sh
```

脚本会复用 `target/android` 下已准备好的 Corretto 17、Gradle 8.10.2 和 SDK，也可以使用系统的 JDK、`ANDROID_HOME` 和仓库的 Gradle Wrapper。首次构建完成后可以加 `--offline` 使用已缓存的依赖。测试、签名和资源校验通过后，安装包与 SHA-256 校验文件保存在 `dist/android/`。

脚本传入的 `-PsideBySide=true` 只影响调试包，Windows 也可使用。应用会显示为“NovelHub 测试版”，包名为 `com.novelhub.android.debug`，有独立的私有书库和设置。后续要覆盖更新这个测试版，需保留同一份调试签名。使用本地 SDK 时请保留 `target/android/android-home/debug.keystore`，不要提交到仓库。正式版仍使用原包名和发布签名流程。

本机临时工具链如果已在 target/android 下准备好，可复用它构建。路径只写入本机配置，仓库不包含 SDK。

```powershell
$env:ANDROID_HOME = "$PWD\target\android\sdk"
$env:GRADLE_USER_HOME = "$PWD\target\android\gradle-home"
.\target\android\gradle\bin\gradle.bat -p android :app:assembleRelease
```

## 核心与前端

- [番茄 v2.5.3](https://github.com/zhongbai2333/Tomato-Novel-Downloader/tree/v2.5.3) 使用 reqwest 的 rustls-tls。默认下载上游 Android ARM64 可执行文件并检查 SHA-256、ELF 架构和 Android 加载器。可传入 `--file 文件路径` 使用离线副本。构建以原始字节打包到 lib/arm64-v8a/libtomatocore.so，安装后由 nativeLibraryDir 运行。
- 启动时检查监听日志、匿名 401 和带认证头的状态响应。在 /api/login 换取 HttpOnly 会话 Cookie，WebView 可直接发送 POST。只允许 127.0.0.1 使用明文 HTTP。应用不向 JS 传递核心口令。
- 自行编译需要 Rust、cargo-ndk、aarch64-linux-android 目标、NDK 和上游源码。执行 `python android/core.py --source ../Tomato-Novel-Downloader`。脚本在临时检出中禁用默认特性和桌面剪贴板、TTS，保留 official-api，需具备同级 Tomato-Novel-Official-API 私有依赖。加 `--public` 可以调用上游公开构建脚本，但无法使用番茄关键词搜索。签名脚本只接受固定哈希的官方版本。源码交叉编译路径尚未实测。
- Gradle 从仓库根目录同步桥接、桌面脚本和插画，手机样式仅在 Android 加载。WebView 内禁止跳转到外部页面，HTTPS 链接交给系统浏览器。
- “其他小说”与 Windows 共用 [16 条书源规则](app/src/main/assets/rules/main.json)，包括 [so-novel v1.12.1](https://github.com/freeok/so-novel/tree/v1.12.1) 默认的 13 个书源，以及笔趣屋、速读谷、燃文小说网。[Kotlin 实现](other-engine/src/main/kotlin/com/novelhub/engine) 使用 OkHttp、Jsoup 和系统 JSON，按规则解析目录与章节，不调用桌面 JVM 或通用脚本引擎。HTTP 书源只尝试同域 HTTPS。站点不支持 HTTPS、跳转到其他域名或网页结构改变时可能无法使用。
- 其他小说预览缓存目录，显示前 8 章与最后 4 章。下载支持范围选择、取消、重名编号、TXT 和 EPUB。章节失败后最多退避重试两次。正文缓存位于应用 cache/chapters，可由系统释放。重启后其他小说未完成任务需点击继续，恢复时会重新解析目录。
- 书籍原件在应用私有目录。Android 10 及以上在任务结束后通过 MediaStore 复制成品到 Download/NovelHub/番茄小说 或 Download/NovelHub/其他小说。旧系统从应用书库打开或分享。Android 13 及以上首次启动下载时请求通知权限。拒绝后可在任务页查看进度。

## 本地签名

PowerShell 7 下运行 `./android/sign.ps1`。默认读取用户目录下 .android/novelhub-signing/novelhub.p12，别名 novelhub，以及由 Windows DPAPI 保护的 password.dpapi。可用 -KeyDirectory 指定密钥目录，并通过 NOVELHUB_KEY_PASSWORD 环境变量传入密码。脚本检查签名、对齐、核心、规则与许可证，在 dist/android 写入 APK 和 SHA256SUMS.txt。不要提交密钥或密码。DPAPI 密文依赖当前 Windows 用户环境，迁移构建机前应单独安全备份密钥和密码。

## 验证

```powershell
node tests/bridge.cjs
node tests/mobile.cjs
python tests/session.py
./build.ps1 -Test -CompileOnly
adb devices
python android/smoke-core.py
```

手机布局测试依赖本机 Chrome、playwright-core 和同级番茄源码，也可用 TOMATO_UI 指定 src/ui/web/templates 目录。session.py 使用桌面构建缓存的同版 Windows 核心。smoke-core.py 需要可用的 ARM64 adb 设备。它推送临时核心，检查匿名和已认证请求，结束时清理临时目录。

离线引擎测试覆盖搜索、分页预览、缓存复用、重试、选章、取消、重名、XML 解析和 1,001 章导出。手机布局测试覆盖 360、390、412 三种宽度及浅色、深色两种主题。

### 真机回归测试清单

在 Android 10、12、14、15 的 ARM64 设备上核对以下项目。

- 从签名 APK 冷启动，验证双源搜索、预览、选章和完成通知。对有权获取的内容进行测试。
- 锁屏至少 5 分钟，检查进度、取消、弱网、断网后恢复、通知拒绝和返回手势。
- 检查公共目录、重复文件名、第三方阅读器打开及分享。记录长书的峰值内存与电池消耗。
- 确认签名更新安装保留应用数据。

APK 内的 assets/licenses 包含 [Tomato MIT](../licenses/Tomato-MIT.txt)、[AGPL-3.0](../licenses/AGPL-3.0.txt)、so-novel 免责声明及修改源码链接。公开分发时应同时提供与该构建匹配的源码。
