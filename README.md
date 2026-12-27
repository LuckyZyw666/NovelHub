# NovelHub · 双源小说下载器

NovelHub 将两个已有的下载项目整合到同一个 Windows 桌面窗口中。顶部可以切换“番茄小说”和“其他小说”，切换时后台任务继续运行。两边分别管理书库、任务、历史和配置。

![NovelHub 搜索界面](assets/search.png)

按 `Ctrl+K` 回到当前书源的搜索框。点击首页封面会搜索对应书名，实际版本取决于书源。每个书源独立保留本次会话最近的 4 个短关键词，退出后清空。首页[插画](assets/illustrations.md)随程序内置。

## 项目来源与致谢

感谢两位上游作者和社区贡献者。NovelHub 是独立的第三方整合版，与上游项目没有官方隶属关系。

| 上游项目 | 使用内容 | 许可与说明 |
| --- | --- | --- |
| [zhongbai2333/Tomato-Novel-Downloader](https://github.com/zhongbai2333/Tomato-Novel-Downloader/tree/v2.5.3) | v2.5.3 的 Win64 发布程序、Web UI、图标 | [上游仓库 MIT 声明](licenses/Tomato-MIT.txt)，版权归 zhongbai2333。发布程序包含未公开的接口依赖 |
| [freeok/so-novel](https://github.com/freeok/so-novel/tree/v1.12.1) | v1.12.1 的书源规则、搜索与解析组件、文件合并功能和配套 Java 运行时 | [AGPL-3.0](licenses/AGPL-3.0.txt) · [上游免责声明](licenses/so-novel-DISCLAIMER.md) |

本仓库新增 WinForms 与 WebView2 桌面窗口、来源切换、分源保存和任务管理，以及连接 so-novel 的 Java 适配程序。网页布局沿用番茄项目，通过桌面脚本扩展。两个上游下载核心均由构建脚本从原作者发布页获取，仓库不存放其二进制文件。

构建后双击 `dist/小说下载器/小说下载器.exe` 可启动应用。绿色包与 MSI 位于 dist 下。详细操作见[使用说明](使用说明.txt)。请仅下载你有权获取的内容。

## 下载来源

- 番茄小说使用原项目的 Win64 v2.5.3 核心。窗口通过会话密码访问绑定在本机的随机端口，沿用上游 Web UI 和下载功能。
- 其他小说使用 [so-novel v1.12.1](https://github.com/freeok/so-novel/releases/tag/v1.12.1) 的 app.jar、默认 main.json 和配套 Java 运行时。NovelWorker.java 直接调用搜索、目录、正文和合并组件，通过标准输入输出与窗口通信，不启动第二个 Web 服务。仅匹配默认规则内的书源，不配置外部代理或验证绕过服务。
- “其他小说”首次查询时启动 Java 进程，后续搜索和预览复用该进程。取消查询会中断当前请求，应用退出时关闭进程。加入队列时保存预览的目录和书籍信息，每个下载任务在独立进程和临时目录中合并，按加入顺序写入书库。同名文件自动编号。
- 章节失败时按书源或配置指定的次数重试，默认配置为 3 次，等待时间逐次加倍。默认仅在所选章节全部成功后导出。预览时可单独勾选允许导出缺章文件，文件名带有 `[缺章]`，失败章号可在任务和历史中查看。全部失败时不会生成文件。
- 已成功的章节以明文缓存在 `%LOCALAPPDATA%\NovelHub\cache`，按书籍链接和导出格式隔离。缓存有效期为 7 天，查询进程启动时清理过期条目。重新预览并提交相同格式的任务时，章节序号、链接和标题均未变化的有效缓存可直接复用。若原站修改了正文但这些信息没变，可退出应用后清空该目录，再重新下载。
- 格式、路径和最近 300 条历史保存在 `%LOCALAPPDATA%\NovelHub\other.json`。取消下载或退出会中止任务。重启后需手动重新提交，仍可复用有效缓存。

## 从仓库构建

Windows x64，PowerShell 7，.NET Framework 4.8、WebView2 和 JDK 21。按需用 -Jdk 指定 JDK 根目录。从本仓库根目录执行以下命令。

```powershell
.\build.ps1 -Test
```

脚本从 GitHub 和 NuGet 获取固定版本，校验 SHA-256 后编译。依赖缓存位于 target/desktop-cache 和 target/novel-cache。加 -CompileOnly 可跳过打包，加 -PortableOnly 可跳过 MSI。-Test 在隔离目录验证双源切换、运行时、书库、配置与退出。显式设置环境变量 NOVELHUB_LIVE_TEST=1 后再执行 -Test，可额外通过界面查询《西游记》，预览指定书源的吴承恩原著，导出第一章，并核对切源后的任务和书库。此测试依赖外部站点。

构建完成后，可运行 `./tests/worker.ps1 -Jdk <JDK 21 目录>`。测试用本地模拟页面验证预览、章节重试、缺章导出、缓存续用和过期处理，不访问外部书站。

## 许可文件

构建产物随附番茄项目的 MIT 声明、[msedge-tts 许可](licenses/msedge-tts-LICENSE.txt) 和 WebView2 许可。SoNovel 目录保留原始 AGPL-3.0 许可、免责声明及对应版本的上游源码压缩包。[Java 适配程序](NovelWorker.java) 标注为 AGPL-3.0-or-later，源码一并提供。Java 运行时附有自身的 legal 和 NOTICE 文件。本地打包产物未做数字签名。

各上游许可分别适用于对应组件。本仓库暂未为其余新增代码选择统一授权，公开分发前还需核对完整组合的授权范围和对应源码要求。
