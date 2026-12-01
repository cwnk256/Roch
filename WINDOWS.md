# Roch Windows 桌面版

用当前 Windows 用户运行 `Roch-Setup.exe`，然后从开始菜单打开 Roch。安装程序默认使用 `%LOCALAPPDATA%\Programs\Roch`，支持沿用旧版安装目录。桌面版提供文档导入、问答、文件检索、总结、对比、引用核验和 PDF 导出。首次启动时创建本用户的独立桌面数据环境。

安装前可在 PowerShell 执行 `Get-FileHash .\Roch-Setup.exe -Algorithm SHA256`，与随包的 `Roch-Setup.exe.sha256` 对照。未签名验收包可能显示 Windows 的未知发布者提示。核对交付来源和校验值后再安装。

## 首次使用

1. 安装并启动 [Docker Desktop](https://docs.docker.com/desktop/setup/install/windows-install/)，使用 Linux 容器。Roch 启动页可创建自己的 PostgreSQL 和 Milvus 服务。首次拉取 Docker 镜像需要联网。端口已被占用时，在启动页修改连接端口后重试。
2. 安装 [LM Studio](https://lmstudio.ai/download)，下载一个支持结构化输出的生成模型和一个嵌入模型。在 LM Studio 的 Developer 页面启动本地服务，保持只监听本机。
3. 打开 Roch 的「设置」。Roch 会检测 LM Studio 中已经下载的模型。确认或改选两个模型，再点「一键配置」。Roch 会加载所选的本地模型，测试生成能力，读取嵌入维度并保存。使用自定义本机端口时，可在「高级设置」修改地址。然后导入资料，在「总结 / 报告」中创建任务。

LM Studio 服务启动后，切回 Roch 会刷新列表，也可以点「重新检测」。新增模型可直接从列表选用。已保存的模型如果已删除，Roch 会提示选择可用的生成模型，或恢复原嵌入模型。已有知识库索引时，嵌入模型、地址和维度会锁定。设置需要重启时，Roch 会尝试重启，有运行中的任务时可稍后通过「重启 Roch」应用。

安装包包含应用所需的 Java 和 .NET 运行时。缺少 WebView2 Runtime 时，安装程序会提供下载入口。安装 Microsoft Edge WebView2 Evergreen Runtime 后，从开始菜单打开 Roch，或在启动页点「重新检查」。调用高德和 Firecrawl 须联网，可在「设置」中填写自己申请的密钥。本地问答和报告走 LM Studio。需要工具调用时请选支持该能力的生成模型。[WebView2 Runtime 下载](https://developer.microsoft.com/microsoft-edge/webview2/#download-section)

## 启动检查

直接打开 Roch 时，启动页会检查 WebView2、随包文件、Docker Desktop、Compose 和存储服务。全部就绪且已检测到配置中的 LM Studio 模型时，Roch 会自动进入工作台。

- 未检测到 Docker Desktop 时，使用启动页上的官网和 Windows 安装教程。安装后打开 Docker Desktop，等待 Linux 引擎就绪，再点「重新检查」。使用 WSL 后端时，可从引擎提示打开 WSL 指南。
- 存储未就绪时，点「启动存储服务」。Roch 会下载缺少的镜像并等待服务就绪。确认端口冲突后，可展开「高级选项」修改端口；其他故障可使用「查看日志」。
- WebView2 缺失时，从启动页进入 Microsoft 下载页。缺少 Roch 随包的 Java 或后端程序时，可用 Roch 安装包重新安装到当前目录。
- LM Studio 未连接、缺少模型或未配置时，可以「进入工作台」或「去配置模型」。「重新检测模型」只更新模型状态。LM Studio 的 Developer 页面提供本地服务开关。
- 需要手动修改端口或 OCR 设置时，从开始菜单打开 **Roch Startup Options**。该入口会先显示高级选项和启动检查操作。

## 扫描 PDF 识别

全新配置默认启用 OCR，升级时沿用本机保存的设置。OCR 首次构建需联网下载 Linux amd64 依赖和模型，启动页会等待识别服务通过健康检查再启动工作台。如提示存储未就绪，点「启动存储服务」。要修改 OCR 端口或开关，退出 Roch 后从开始菜单打开 **Roch Startup Options**，在「高级选项」调整并点「检查并启动」。OCR 服务仅监听本机回环地址。启动失败时可点「关闭 OCR 后继续」，仍可导入带文字层的 PDF。

识别过的报告证据可展开查看扫描页及识别位置，也可打开原 PDF。OCR 进程使用本机容器，后续嵌入与报告生成使用设置中的模型地址。[OCR 构建与协议](ocr/README.md)

## 设置与数据

- 生成模型、温度、Top P 和最大输出 token 数在保存后作用于新任务及后续问答。报告创建时还会记录输出目录，失败任务重试沿用原记录。按文件重试对比提取时沿用原报告与证据，使用提交时生效的模型、生成参数和输出目录。重新导出使用当前输出目录。
- 报告默认写入 `%LOCALAPPDATA%\Roch\reports`。可以更改为其他本机目录。旧报告按记录路径读取，移动目录前先备份。
- 嵌入模型与向量索引绑定。已有索引时，应用会拦截改变向量空间的设置。
- `%LOCALAPPDATA%\Roch` 保存当前用户的设置、原件和日志。知识库的文档索引和会话记录保存在 Roch 的专用 Docker 卷中。备份时同时保留这些卷、应用数据目录和自选报告目录。
- 退出 Roch 会结束本次启动的后端，Docker 存储服务和 LM Studio 继续由用户管理。启动页可打开日志目录。
- 关闭窗口时，Roch 会显示退出进度。导入或报告任务正在运行时，可以取消退出并等待任务完成。若清理超时，可在窗口中重试退出，相关阶段记录在应用数据目录的 `logs/launcher.log`。
- Firecrawl 和高德密钥以当前 Windows 用户加密保存，重启 Roch 后生效。

## 升级、卸载与恢复

1. 等待报告任务完成，关闭 Roch。保留旧安装包，在独立位置备份整个 `%LOCALAPPDATA%\Roch` 和设置中使用过的自选报告目录。恢复加密密钥时使用同一个 Windows 用户。
2. 用下面的命令核对旧版 Roch 的 Docker 项目及卷名。在 Docker Desktop 的 Containers 页面停止该项目，再在 Volumes 页面将列出的 PostgreSQL、Milvus、etcd 和 MinIO 卷分别导出为本地文件，记录卷名与备份的对应关系。Docker Desktop 导出卷需要登录，命令行备份方法见 Docker 文档。[Docker Desktop 导出](https://docs.docker.com/desktop/use-desktop/volumes/#export-a-volume) · [Docker 命令行备份与恢复](https://docs.docker.com/engine/storage/volumes/#back-up-restore-or-migrate-data-volumes)

   ```powershell
   $rochStorage = Get-Content -Raw -LiteralPath (Join-Path $env:LOCALAPPDATA 'Roch/storage.json') | ConvertFrom-Json
   $rochStorage.Project
   docker --context desktop-linux volume ls --filter "label=com.docker.compose.project=$($rochStorage.Project)" --format '{{.Name}}'
   ```

3. 用原 Windows 用户运行新版安装包，沿用旧安装目录。Roch 保留原来的 Docker 项目、数据库和 MinIO 配置。若启动页提示存储未就绪，点「启动存储服务」。检测到待升级的旧数据库时，Roch 会先询问是否已完成备份。完成备份后选择继续，待工作台打开后核对历史文档、报告及证据。

升级和卸载均保留应用数据、专用 Docker 卷及自选报告目录。若需回到旧版，先关闭 Roch 并停止该 Docker 项目，保留升级后的副本，再成套恢复升级前的应用数据、各卷和自选报告目录。使用原 Windows 用户安装旧包后启动并核对数据。新版数据库完成迁移后，回退旧版需要使用迁移前的备份。

## 构建安装包

构建使用 Windows x64、仓库 POM 指定的 Java 21、Maven、Node.js/npm、`desktop/global.json` 指定的 .NET SDK 和 Inno Setup 7。在仓库根目录运行以下命令。若构建工具未加入 PATH，可传入 `-Maven`、`-Dotnet`、`-InnoCompiler` 的绝对路径。

```powershell
.\scripts\build-windows.ps1 -JavaHome $env:JAVA_HOME
```

产物位于 `dist/windows`。有代码签名证书时，可传入 `-SigningThumbprint`，并通过 `-SignTool` 指定 Windows SDK 中的 `signtool.exe`。构建脚本据此签名安装包和卸载程序。

验收时可用 `-PayloadOutputDirectory` 将安装包内的文件另存到一个新目录。在专用 PowerShell 窗口把 `ROCH_DESKTOP_DATA_HOME` 设置为一个新的绝对目录，再运行该目录中的 `Roch.exe`。启动器会使用单独的应用数据目录，并为新数据创建独立的 Docker 项目。关闭验收窗口后，从常用环境启动 Roch 会使用原有目录。npm 的命令行脚本需要直接通过 Node.js 执行时，可用 `-NpmCli` 指定 `npm-cli.js` 的路径。

网页版的开发和服务器运行方式见 [README](README.md)。
