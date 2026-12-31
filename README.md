# NovelHub · 双源小说下载器

[下载 Android 版](https://github.com/LuckyZyw666/NovelHub/releases/latest) · [下载 Windows 版](https://github.com/LuckyZyw666/NovelHub/releases/tag/v1.1.0) · [Android 使用、构建与签名说明](android/README.md)

Android 最新版为 [v2.1.0](https://github.com/LuckyZyw666/NovelHub/releases/tag/v2.1.0)，新增经典公版书源（维基文库）、老书/经典书源与书源默认开关/提示、OpenCC 繁转简、搜索与阅读诊断日志、双缓冲预加载翻页优化及直线进度条。**从 v1.1.0 升级的用户请先导出书籍，卸载旧版后再安装新版**（v1.2.0 起更换了发布签名，卸载会清除应用私有数据；已安装 v1.2.x / v2.0.0 的用户可直接覆盖或在应用内更新）。Windows 版当前发布页为 v1.1.0，可选 MSI 安装包或 ZIP 绿色包。

NovelHub 将两个已有的下载项目整合到同一个桌面窗口和 Android 应用中。顶部可以切换“番茄小说”和“其他小说”，切换时后台任务继续运行，两边分别管理书库、任务、历史和配置。双端前端统一采用暖粉中性 Bento 界面，支持在「通透玻璃」和「凝练磨砂」间切换风格（桌面端自动保存偏好）。

![NovelHub 搜索界面](assets/search.png)

按 `Ctrl+K` 回到当前书源的搜索框。点击首页封面会搜索对应书名，实际版本取决于书源。每个书源独立保留本次会话最近的 4 个短关键词，退出后清空。首页[插画](assets/illustrations.md)随程序内置。

## Android 版亮点（v2.1.0）

| 浅色模式 | 深色模式 |
| :---: | :---: |
| <img src="assets/android-light.png" alt="NovelHub Android 浅色界面" width="280"> | <img src="assets/android-dark.png" alt="NovelHub Android 深色界面" width="280"> |

- **内置阅读器**：支持在应用内直接阅读已下载的 EPUB（基于 foliate-js）和 TXT 书籍；提供素白、暖纸、护眼、浅蓝、羊皮、牛皮、墨灰、夜间 8 种背景，滑动、仿真、覆盖、无动画、滚动 5 种翻页模式，以及字号（14–28）、三档行距（紧凑 / 舒适 / 宽松）、章节目录搜索/定位/正倒序切换、阅读进度记忆、分享和外部阅读器打开兜底。
- **界面与交互**：暖粉中性 Bento 界面、直线进度条、移动端胶囊导航，支持玻璃风格切换与浅色/深色主题。
- **下载速度与续传**：优化其他小说并发与非阻塞重试调度，支持任务续传和缺章重试；后台下载时持有 CPU 与 Wi-Fi 锁并监控任务状态，设置页提供系统电池优化状态检测与跳转引导。
- **下载日志**：自动记录任务与系统事件，支持在“设置 → 运行状态 → 下载日志”中查看、分享，或导出到 `Download/NovelHub/日志/`。
- **应用内更新与书源热更新**：默认读取官方 HTTPS 更新清单，支持镜像前缀回退、安装包签名校验以及书源规则在线更新与回退内置。

更多构建、签名与发版细节见 [android/README.md](android/README.md)。

## 项目来源与致谢

感谢两位上游作者和社区贡献者。NovelHub 是独立的第三方整合版，与上游项目没有官方隶属关系。

| 上游项目 | 使用内容 | 许可与说明 |
| --- | --- | --- |
| [zhongbai2333/Tomato-Novel-Downloader](https://github.com/zhongbai2333/Tomato-Novel-Downloader/tree/v2.5.3) | v2.5.3 的 Win64 发布程序、Web UI、图标 | [上游仓库 MIT 声明](licenses/Tomato-MIT.txt)，版权归 zhongbai2333。发布程序包含未公开的接口依赖 |
| [freeok/so-novel](https://github.com/freeok/so-novel/tree/v1.12.1) | v1.12.1 的书源规则、搜索与解析组件、文件合并功能和配套 Java 运行时 | [AGPL-3.0](licenses/AGPL-3.0.txt) · [上游免责声明](licenses/so-novel-DISCLAIMER.md) |
| [johnfactotum/foliate-js](https://github.com/johnfactotum/foliate-js) | Android 内置 EPUB 阅读引擎 | [MIT](licenses/foliate-js-MIT.txt)，版权归 John Factotum |

本仓库新增 WinForms 与 WebView2 桌面窗口、Android 客户端与内置阅读器、来源切换、分源保存和任务管理，以及连接 so-novel 的 Java 适配程序。网页布局沿用番茄项目，通过桌面脚本和手机样式扩展。两个上游下载核心均由构建脚本从原作者发布页获取，仓库不存放其二进制文件。

构建后双击 `dist/小说下载器/小说下载器.exe` 可启动应用。绿色包与 MSI 位于 dist 下。详细操作见[使用说明](使用说明.txt)。请仅下载你有权获取的内容。

## 下载来源

- 番茄小说使用原项目的 Win64 v2.5.3 核心。窗口通过会话密码访问绑定在本机的随机端口，沿用上游 Web UI 和下载功能。
- 其他小说使用 [so-novel v1.12.1](https://github.com/freeok/so-novel/releases/tag/v1.12.1) 的 app.jar 和配套 Java 运行时。Windows 和 Android 共用仓库内的 [main.json](android/app/src/main/assets/rules/main.json)，保留 so-novel 原有 13 个书源中支持有效 HTTPS 的 7 个（已移除仅支持 HTTP 或 TLS 证书失效的香书小说、梦书中文、鸟书网、笔尖中文、悠久小说网、阅读库），并新增笔趣屋、速读谷、燃文小说网，以及落霞读书、落霞小说、努努书坊、飘天文学、黄金屋中文（共 15 条，Android 端支持可选 `search.charset` GBK 编码与 `search.bookUrl` 字段）。NovelWorker.java 直接调用搜索、目录、正文和合并组件，通过标准输入输出与窗口通信，不启动第二个 Web 服务。仅匹配内置规则中的书源，不配置外部代理或验证绕过服务。
- 顶部新增“经典公版”入口（Android 端），基于中英文维基文库 MediaWiki API（免费合法、无代理），自动将中文维基文库正文转为简体，复用现有预览、队列、缓存与内置阅读器。
- 新增规则参考了 so-novel 的 [v1.12.1 备用书源](https://github.com/freeok/so-novel/tree/v1.12.1/bundle/rules)和 [v1.11.0 燃文规则](https://github.com/freeok/so-novel/blob/v1.11.0/bundle/rules/main.json)，并按各站实际页面调整。部分站点有地区或请求频率限制。燃文小说网在测试网络中出现过 Java 客户端连接中断，若持续报错可在“运行状态”取消勾选。
- “其他小说”首次查询时启动 Java 进程，后续搜索和预览复用该进程。取消查询会中断当前请求，应用退出时关闭进程。加入队列时保存预览的目录和书籍信息，每个下载任务在独立进程和临时目录中合并，按加入顺序写入书库。同名文件自动编号。
- 在“其他小说 → 运行状态”中可一键检测 15 个内置书源的首页响应和耗时。检测包含未勾选的书源，首页可访问不保证搜索、目录或正文解析成功。取消勾选后，下次关键词搜索会跳过该站，仍可使用已知链接和已有任务。每个书源最多返回 100 条候选结果，按书名和作者合并，可在书源栏切换版本。作者不明的结果分开显示。
- Windows 和 Android 在关键词搜索时自动检查详情和目录，优先检查书名或作者完全匹配的版本。能解析出章节的版本会陆续显示，点击预览时直接复用本次搜索的目录。每个版本最多检测 6 秒，每个书源的目录检测最多用 12 秒。超时、解析失败或未完成检测的版本不显示。搜索范围过大时可用完整书名重试，或直接粘贴详情链接。检测不读取章节正文。
- 搜索时可展开书源异常列表，查看访问受限、页面不存在、请求频繁、证书异常等提示。章节遇到 HTTP 429 限流时会等待至少 1 秒再重试，其他 HTTP 4xx 不重复请求。可重试的失败按书源或配置指定的次数重试，等待时间逐次加倍。默认仅在所选章节全部成功后导出。预览时可单独勾选允许导出缺章文件，文件名带有 `[缺章]`，失败章号可在任务和历史中查看。全部失败时不会生成文件。
- 已成功的章节以明文缓存在 `%LOCALAPPDATA%\NovelHub\cache`，按书籍链接和导出格式隔离。缓存有效期为 7 天，查询进程启动时清理过期条目，此后收到新查询时每隔 6 小时最多清理一次。重新预览并提交相同格式的任务时，章节序号、链接和标题均未变化的有效缓存可直接复用。若原站修改了正文但这些信息没变，可退出应用后清空该目录，再重新下载。
- 格式、路径、书源开关、未完成任务和最近 300 条历史保存在 `%LOCALAPPDATA%\NovelHub\other.json`，待恢复的书籍目录快照保存在同级 `queue` 目录。退出会中断当前下载，重启后可在“下载任务”中选择继续或放弃。继续时沿用之前的目录、范围和格式，若需要最新目录请重新预览。主动取消的任务不会恢复。
- “下载任务”可清除完整下载的记录。“下载历史”支持搜索、单条删除和全部清空。清理记录不会删除书籍文件。“下载库”包含子目录中的 TXT、EPUB、PDF 文件，可按名称、路径或格式筛选，使用默认程序打开或在资源管理器中定位。

## 从仓库构建

Windows x64，PowerShell 7，.NET Framework 4.8、WebView2 和 JDK 21。按需用 -Jdk 指定 JDK 根目录。从本仓库根目录执行以下命令。

```powershell
.\build.ps1 -Test
```

脚本从 GitHub 和 NuGet 获取固定版本，校验 SHA-256 后编译。依赖缓存位于 target/desktop-cache 和 target/novel-cache。加 -CompileOnly 可跳过打包，加 -PortableOnly 可跳过 MSI。-Test 在隔离目录验证双源切换、运行时、书库、配置与退出。显式设置环境变量 NOVELHUB_LIVE_TEST=1 后再执行 -Test，可额外通过界面查询《西游记》，预览指定书源的吴承恩原著，导出第一章，并核对切源后的任务和书库。此测试依赖外部站点。

构建完成后，可运行 `./tests/worker.ps1 -Jdk <JDK 21 目录>`。测试用本地模拟页面验证预览、章节重试、缺章导出、缓存续用和过期处理，不访问外部书站。

## 许可文件

构建产物随附番茄项目的 MIT 声明、[msedge-tts 许可](licenses/msedge-tts-LICENSE.txt) 和 WebView2 许可。Android 包的 `assets/licenses` 另随附 [foliate-js MIT 许可](licenses/foliate-js-MIT.txt)。SoNovel 目录保留原始 AGPL-3.0 许可、免责声明及对应版本的上游源码压缩包。[Java 适配程序](NovelWorker.java) 标注为 AGPL-3.0-or-later，源码一并提供。Java 运行时附有自身的 legal 和 NOTICE 文件。Windows 安装包和绿色包未做数字签名，Android 发布 APK 已签名。

各上游许可分别适用于对应组件。本仓库暂未为其余新增代码选择统一授权，公开分发前还需核对完整组合的授权范围和对应源码要求。
