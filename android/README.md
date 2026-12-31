# NovelHub Android

支持 ARM64 手机，最低 Android 8.0（API 26），目标 API 35。需要支持现代 JavaScript 和 HTML dialog 的 Android System WebView。

| 浅色模式 | 深色模式 |
| :---: | :---: |
| <img src="../assets/android-light.png" alt="NovelHub Android 浅色界面" width="280"> | <img src="../assets/android-dark.png" alt="NovelHub Android 深色界面" width="280"> |

**从 v1.1.0 迁移**　自 v1.2.0 起启用新的发布签名，当前最新版本 [v2.1.0](https://github.com/LuckyZyw666/NovelHub/releases/tag/v2.1.0) 沿用该签名。已装 [v1.1.0](https://github.com/LuckyZyw666/NovelHub/releases/tag/v1.1.0) 的用户，请先将书籍导出到应用外并确认可以打开，再卸载旧版、安装新版。卸载会清除应用私有书库、设置和历史记录。已装 v1.2.x / v2.0.0 的用户可直接覆盖或通过“设置 → 偏好设置 → 版本与更新”升级。首次安装可直接使用新版 APK。

## 构建

在仓库根目录运行，使用 Python 3.10+、JDK 17、Android SDK Platform 35、Build Tools 35.0.0。设置 ANDROID_HOME 或在 android/local.properties 指定 sdk.dir。Gradle Wrapper 固定为 8.10.2。

```powershell
python android/core.py
.\android\gradlew.bat -p android :other-engine:test :app:testDebugUnitTest :app:testReleaseUnitTest :app:lintRelease :app:assembleDebug :app:assembleRelease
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
- Gradle 从仓库根目录同步桥接、桌面脚本和插画，手机样式仅在 Android 加载。双端采用暖粉中性 Bento 界面、直线进度条、移动端胶囊导航与玻璃风格切换。WebView 内禁止跳转到外部页面，HTTPS 链接交给系统浏览器。
- 内置阅读器（[ReaderActivity](app/src/main/java/com/novelhub/android/reader/ReaderActivity.kt)）支持在应用内阅读已下载的 EPUB（基于 foliate-js）和 TXT（基于 [TxtBookIndex](app/src/main/java/com/novelhub/android/reader/TxtBookIndex.kt)）书籍；提供素白、暖纸、护眼、浅蓝、羊皮、牛皮、墨灰、夜间 8 种背景，滑动、仿真、覆盖、无动画、滚动 5 种翻页模式，支持字号（14–28）、三档行距（紧凑 / 舒适 / 宽松）、章节目录搜索/定位/正倒序切换、阅读进度记忆、分享及外部阅读器打开兜底。
- “其他小说”与 Windows 共用 [15 条书源规则](app/src/main/assets/rules/main.json)，包含 [so-novel v1.12.1](https://github.com/freeok/so-novel/tree/v1.12.1) 默认规则中支持有效 HTTPS 的 7 个书源（已移除仅支持 HTTP 或 TLS 证书失效的香书小说、梦书中文、鸟书网、笔尖中文、悠久小说网、阅读库）、笔趣屋、速读谷、燃文小说网，以及实测可直连的老书/经典书源（落霞读书、落霞小说、努努书坊、飘天文学、黄金屋中文）。[Kotlin 实现](other-engine/src/main/kotlin/com/novelhub/engine) 使用 OkHttp、Jsoup 和系统 JSON，支持可选 `search.charset`（如 `gbk`）、`search.bookUrl` 以及默认开关与提示字段（`defaultEnabled`、`tag`、`note`；黄金屋中文、飘天文学、笔趣阁52 默认关闭并提示网络限制，第八中文网 `checkTimeout` 调高为 12 秒，笔趣阁52 启用 `desktopLayout`），不调用桌面 JVM 或通用脚本引擎。HTTP 书源只尝试同域 HTTPS。站点不支持 HTTPS、跳转到其他域名或网页结构改变时可能无法使用。
- “经典公版”为独立的合法公版书入口，内置中英文维基文库适配器（[WikisourceSource](other-engine/src/main/kotlin/com/novelhub/engine/WikisourceSource.kt)），中文版通过 `variant=zh-hans` 转为简体，复用现有预览、任务队列、缓存、EPUB/TXT 导出和内置阅读器。
- 其他小说预览缓存目录，显示前 8 章与最后 4 章。下载支持范围选择、取消、续传、缺章重试、重名编号、TXT 和 EPUB；内置基于 OpenCC 词典（Apache-2.0，`OpenCC-Apache-2.0.txt`）的纯 Kotlin 繁转简转换器（[ZhConverter](other-engine/src/main/kotlin/com/novelhub/engine/ZhConverter.kt)）：配置页提供默认关闭的全局“导出时繁体转简体”开关，仅转换导出的成品文件而不修改章节缓存与搜索/预览；书库页识别到繁体 TXT/EPUB 时会在“阅读”按钮左侧显示“转简体”按钮，生成简体副本并同步至系统下载目录。并发与退避重试采用非阻塞调度，不占用空闲工作线程。正文缓存位于应用 cache/chapters，可由系统释放。重启后其他小说未完成任务需点击继续，恢复时会重新解析目录。
- 书籍原件在应用私有目录。Android 10 及以上在任务结束后通过 MediaStore 复制成品到 Download/NovelHub/番茄小说 或 Download/NovelHub/其他小说。旧系统从应用书库打开或分享。Android 13 及以上首次启动下载时请求通知权限。拒绝后可在任务页查看进度。
- 后台下载期间通过前台服务监控进度，并按需持有 CPU `WakeLock` 与 `WifiLock`（[DownloadLocks](app/src/main/java/com/novelhub/android/service/DownloadLocks.kt)）。设置页提供系统电池优化豁免状态检测与跳转引导，以及下载日志查看、分享和导出（`Download/NovelHub/日志/`）。

## 本地签名

从 v1.2.0 起，正式包沿用别名 `novelhub` 的新发布密钥。公开签名证书的 SHA-256 为 `9b0738d3205b9d7ac28bdb733c4ce1c320bc4e1ca874c0b34f67391fbe8b7ea9`。可运行 `apksigner verify --print-certs 文件名.apk` 核对。

macOS 构建机的密钥文件位于 `~/.android/novelhub-signing/novelhub.p12`，密码由登录钥匙串保管，服务名为 `com.novelhub.android.release`，账户为 `novelhub`。换机前请分别安全备份密钥和密码。不要上传到仓库或 Release。以下命令在仓库根目录运行，需设置 `ANDROID_HOME`、完成 Release 构建并确保 JDK 可用。

```sh
(
  set -eu
  tools="$ANDROID_HOME/build-tools/35.0.0"
  version=$(sed -n 's/^versionName=//p' android/version.properties)
  apk="dist/android/NovelHub-$version-arm64-v8a.apk"
  mkdir -p dist/android
  NOVELHUB_KEY_PASSWORD=$(security find-generic-password -s com.novelhub.android.release -a novelhub -w)
  export NOVELHUB_KEY_PASSWORD
  "$tools/apksigner" sign --ks "$HOME/.android/novelhub-signing/novelhub.p12" --ks-key-alias novelhub \
    --ks-pass env:NOVELHUB_KEY_PASSWORD --v4-signing-enabled false --out "$apk" \
    android/app/build/outputs/apk/release/app-release-unsigned.apk
  unset NOVELHUB_KEY_PASSWORD
  "$tools/apksigner" verify --print-certs "$apk"
  "$tools/zipalign" -c -P 16 4 "$apk"
  python3 android/verify-apk.py "$apk"
)
```

### Windows 构建机

PowerShell 7 下运行 `./android/sign.ps1`。默认读取用户目录下 .android/novelhub-signing/novelhub.p12，别名 novelhub，以及由 Windows DPAPI 保护的 password.dpapi。可用 -KeyDirectory 指定密钥目录，并通过 NOVELHUB_KEY_PASSWORD 环境变量传入密码。脚本检查签名、对齐、核心、规则与许可证，在 dist/android 写入 APK 和 SHA256SUMS.txt。不要提交密钥或密码。DPAPI 密文依赖当前 Windows 用户环境，迁移构建机前应单独安全备份密钥和密码。

## 发布应用与书源规则

1. 修改 [version.properties](version.properties)。发布 APK 时递增 `versionCode`，修改 `versionName`。修改书源时递增 `rulesVersion`，只有解析协议不兼容时才更改 `rulesSchemaVersion`。番茄核心有独立版本。
2. 在仓库根目录按上文构建并用原发布密钥签名。设置 `ANDROID_HOME` 指向 SDK，确保可执行 Build Tools 35.0.0 的 aapt2 和 apksigner。清单脚本校验签名是否有效，发布前还需将证书指纹与上文 v1.2.0 的发布证书比对。
3. 生成清单。以下命令将书源 URL 固定到已推送的提交，避免后续修改 main 导致摘要失效。

```powershell
$version = ConvertFrom-StringData (Get-Content -Raw android/version.properties)
$apk = "dist/android/NovelHub-$($version.versionName)-arm64-v8a.apk"
$rev = git rev-parse HEAD
python android/generate-manifest.py $apk --notes "支持应用内更新和书源热更新" --rules-notes "内置书源" --rules-url "https://raw.githubusercontent.com/LuckyZyw666/NovelHub/$rev/android/app/src/main/assets/rules/main.json"
```

4. 在对应的 `v<versionName>` GitHub Release 上传签名 APK、`latest.json` 和 `SHA256SUMS.txt`，并将该版本设为 Latest。客户端固定读取 [最新清单](https://github.com/LuckyZyw666/NovelHub/releases/latest/download/latest.json)。仅推送代码不会发布更新。清单协议版本为 1，保留 `ios: null`。
5. 单独发布规则时，使用原签名 APK、原应用版本号和原应用说明，补充 `--published-at YYYY-MM-DD` 保留原发布日期。可用 `--min-app-version-code` 限定最低兼容版本。先发布新规则，再替换该 Release 中的清单和校验文件。

### 镜像、安装与恢复

- 默认不内置代理。可重复传入 `--mirror` 指定 HTTPS 前缀，或通过 `--apk-mirror` 和 `--rules-mirror` 指定完整下载地址。自定义前缀按 `https://mirror.example/https://github.com/…` 拼接。设置页可测试连接、保存或清空前缀。下载会优先重试仍在候选列表中的成功镜像，最终回退直连。
- 默认每 12 小时最多在启动时检查一次，失败不弹窗。规则只在用户选择更新后安装。规则没有独立签名，应用前还需直连 GitHub 核对官方清单。校验失败或无法核对时继续用当前规则。测试版不提示安装正式 APK。
- APK 经大小、摘要、包名、版本和签名校验后，由系统安装器确认。未知来源安装需在系统设置授权。书源更新保留进行中任务，安装 APK 会中断任务。
- 本地规则保存在应用私有的 `files/rules/`。不兼容、损坏或版本低于内置规则时会回退。可点“恢复内置规则”手动切回。重新下载规则允许刷新同一版本。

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

在 Android 8、10、12、14、15 的 ARM64 设备上核对以下项目。

- 从签名 APK 冷启动，验证双源搜索、预览、选章和完成通知。对有权获取的内容进行测试。
- 锁屏至少 5 分钟，检查进度、取消、弱网、断网后恢复、通知拒绝和返回手势。
- 检查公共目录、重复文件名、第三方阅读器打开及分享。记录长书的峰值内存与电池消耗。
- 在两份同签名、含更新功能的 Release 包间测试升级。先拒绝再授予未知来源安装权限，检查返回后继续安装、下载任务中断提醒、浏览器兜底及取消下载清理。
- 核对升级后书库、历史和设置是否保留，冷启动时检查旧 APK 清理。模拟断网、损坏的规则、同版本重下及新版 APK 自带较新规则的回退行为。

APK 内的 assets/licenses 包含 [Tomato MIT](../licenses/Tomato-MIT.txt)、[foliate-js MIT](../licenses/foliate-js-MIT.txt)、[AGPL-3.0](../licenses/AGPL-3.0.txt)、so-novel 免责声明及修改源码链接。公开分发时应同时提供与该构建匹配的源码。
