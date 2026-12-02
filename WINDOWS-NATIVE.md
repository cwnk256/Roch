# Roch 本机版（Windows x64）

运行 `Roch-Native-Setup.exe`。可用 PowerShell 的 `Get-FileHash .\Roch-Native-Setup.exe -Algorithm SHA256` 核对随包校验文件，随后使用开始菜单中的 **Roch Native** 快捷方式打开 Roch。此版本在 Windows 本机运行 PostgreSQL、向量检索和扫描 PDF 识别。

## 安装和首次使用

1. 安装向导会列出随包组件和需要下载的组件。缺少 WebView2 时自动补齐。扫描 PDF 识别默认开启，向导会下载并校验 OCR 权重。下载或校验失败时可重试。也可取消勾选 OCR，先用带文字层的 PDF。
2. 向导会尝试复用本机正在运行的 LM Studio 或 llmster。自定义端口或启用了认证的服务，可以展开「已有模型服务的地址与令牌」填写。没有可用服务时，勾选在线安装并启动官方 llmster。已有服务由原应用管理。
3. 完成安装时可以打开模型设置，也可以稍后在 Roch「设置」操作。从已下载的模型中选择生成和嵌入模型再点「一键配置」。缺少模型时，可以用「下载并配置」获取推荐模型。生成模型是 Gemma 4 E4B，嵌入模型是 BGE-M3。向导显示体积和进度，通过加载、结构化输出和嵌入测试后才保存。模型下载涉及多个 GB，已完成并通过校验的组件可以复用。[Gemma 4](https://lmstudio.ai/models/google/gemma-4-e4b) · [BGE-M3 GGUF](https://huggingface.co/ggml-org/bge-m3-Q8_0-GGUF)
4. 通过「导入」添加本机资料。问答、检索与报告任务需要相应的模型。已有向量索引时，嵌入模型、地址和维度会锁定。切换生成模型会用于新任务。

## 启动、数据和共存

- 首次安装和覆盖升级都会显示安装目录选择页。升级时会预填原安装目录，可以在此页改选仅含 ASCII 字符的目录，例如 `D:\RochNative`。随包 PostgreSQL 在含中文等非 ASCII 字符的安装路径下可能无法初始化。如果旧安装提示本机 PostgreSQL 未能启动，且日志出现 `invalid byte sequence for encoding "UTF8"`，可关闭旧窗口并重新安装到上述目录，继续使用原应用数据。
- 可使用 **Roch Native Startup Options** 快捷方式调整 PostgreSQL 端口或 OCR 开关。应用只监听本机。服务启动失败时，启动页会提供重试、组件准备或日志入口。
- `%LOCALAPPDATA%\RochNative` 保存原件、数据库、配置、下载缓存和日志。报告默认保存在其中的 `reports` 目录。卸载保留这些数据。关闭 Roch 后再备份该目录及自定义报告目录。
- 本机版和 Docker 版的安装及数据相互独立。升级本机版后，可继续使用原有的 **Roch Native** 开始菜单文件夹和快捷方式，包括此前创建的桌面快捷方式。Docker 版仍从原有 **Roch** 快捷方式打开，可访问原来的知识库、会话和报告。
