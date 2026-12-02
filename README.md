# Roch · 智能文档分析与可追溯报告生成系统

[English](README.en.md)

Roch 将本地文档和网页正文整理为知识库，支持文件检索、基于知识库的多轮问答、总结、分析报告和多文档对比。报告中的事实可展开查看来源文件、位置、原文摘录和支持判断，报告可保存并导出为 PDF。

## 选择运行方式

- 在 Windows 桌面使用时，可选择免 Docker 的本机版或依赖 Docker Desktop 的版本。[Windows 桌面版](#windows-桌面版)
- 在浏览器使用或部署 Web 服务时，可用 Compose 一并启动前端、后端和数据服务。[Compose 一键部署](#compose-一键部署)
- 开发和调试时，可在宿主机分别运行前后端，由 Compose 启动数据服务。[宿主机开发](#宿主机开发)

## 界面演示

以下截图来自 Roch 的 Web 工作台，使用合成演示数据。右上角的日月开关可切换浅色和深色。首次访问时跟随系统外观，手动选择后由当前浏览器记住。

### 工作台总览

在仪表盘查看知识库概览、最近的报告任务与文档，或直接导入资料。

![Roch 浅色仪表盘，展示最近工作、最近文档和右上角的颜色模式开关](assets/screenshots/workbench.png)

<details>
<summary>文档管理与切片预览</summary>

按文件名查找已导入的文档，选择文档后可查看切片原文。

![文档管理页面，左侧是文档列表，右侧是所选 PDF 的分页切片预览](assets/screenshots/document-library.png)

</details>

<details>
<summary>多轮问答</summary>

在「多轮问答」新建会话或打开历史会话。回复逐段显示，并按 Markdown 渲染列表、表格和代码块等格式。

![深色多轮问答页面，展示历史会话、Markdown 列表和表格](assets/screenshots/conversation.png)

</details>

<details>
<summary>文档对比与原文核对</summary>

按维度比较文档，展开证据可查看出处、原文摘录和支持状态。带定位信息的 OCR 引文可打开扫描原页并高亮对应区域。

![报告中的文档对比矩阵，展示不同文件给出的检查频率](assets/screenshots/comparison-report.png)

![报告证据展开后展示引文位置、原文摘录和扫描页高亮区域](assets/screenshots/report-evidence.png)

</details>

<details>
<summary>移动端深色界面</summary>

窄屏使用折叠菜单，报告任务可按步骤选择资料、填写要求和设置导出选项。

![移动端深色界面中的报告创建流程，已选择用于对比的文档](assets/screenshots/mobile-dark.png)

</details>

## 当前功能

### 文档与知识库

- 在「导入文档」拖入或多选 TXT、DOCX、PDF、XLSX 和 XLS 文件。点击「开始导入」后逐个处理，页面按文件显示结果，失败的文件可继续提交。后端按原始文件字节计算 MD5 去重。
- 保留标题、章节、代码块和表格结构，按语义切片；PDF 切片携带可用页码。
- 切片保存在 PostgreSQL，向量写入所选运行方式的向量库。支持向量、关键词和混合检索，混合检索使用 RRF 融合，默认使用向量检索。
- 支持文档列表、详情、分页切片查询、原文件下载、删除和重新索引。已有原件时可直接重新索引。
- 启用 OCR 后，可识别扫描 PDF 和混合 PDF 中的扫描区域。OCR 引文保留原文件物理页，带定位信息时可在原页高亮对应区域。[宿主机 OCR](#可选服务--扫描-pdf-ocr) · [桌面版 OCR](#windows-桌面版)
- DOCX、表格或历史切片没有可靠页码时，展示可用章节或切片位置。

### 可追溯报告

- 提供总结（`SUMMARY`）、分析报告（`REPORT`）和多文档对比（`COMPARE`）。
- 报告事实与证据编号关联。后端回查切片所属文档，并核对存档原文摘录；来源匹配状态与模型判断的内容支持状态分别展示。
- 内容支持状态包括支持、部分支持、与原文冲突和证据不足。无引用的陈述会保留缺证标记。
- 报告保存生成时的引文快照，重新读取时检查当前原文件及切片状态，便于识别重建索引或删除后的变化。
- 多文档比较按“维度 × 文档”分别取证。每个有检索结果的单元格由模型按总要求和分章要求选择事实，然后核验引文与字段。单位可以确定性换算时保留原值和换算值。口径不一致、检索失败、提取失败和未找到依据分别说明。
- 分析报告和文档对比提供内置模板。用户可以选择章节、添加额外要求，并在独立的顺序区域排列已选章节。
- 创建任务分步填写，报告按章节阅读，事实和结论分页，对比结果按维度切换。导出配置和下载列表独立展示。
- PDF 内嵌中文字体，提供章节书签、顺序编号或文件位置引用，以及目录和证据附录开关。重新导出读取已保存结果，每次生成独立产物。「导出与下载」在生成后提供本次下载入口，并按时间显示各文件的实际导出设置。
- PDF 正文在结论旁提供「查看详情」。点击后可查看引用编号、支持判断和理由，再点「返回正文」回到对应结论。启用证据附录时，详情中的引用可跳到原文摘录。关闭附录时，详情保留来源、位置和来源核验状态。
- 任务、结果登记、产物及配置持久化。进度通过 SSE 推送，失败可创建新任务重试。
- 多文档对比中，文件列标题下的「重试提取」会重新处理该文件提取失败的维度。其余比较结果和证据复用原报告快照，重试生成新的报告和 PDF。重试沿用已保存的模板、检索和导出设置，使用当前模型，模型和提示词版本单独记录在比较结果的 `extractionRetry` 中。

### 问答与外部资料

- 「多轮问答」支持新会话、历史会话和 SSE 流式回复。工作台提问时启用知识库检索，API 客户端可用 `ragEnabled` 按请求选择。回复支持 Markdown 标题、列表、表格和代码块。
- 在「获取外部网页」中输入网址，可提取正文为 Markdown，再下载 TXT 或直接导入知识库。下载和导入共用文件名，留空时沿用默认名称，填写时自动补齐 `.txt` 后缀。网页引擎支持 Jsoup 和 Firecrawl，使用 Firecrawl 需配置密钥。
- API 另支持 JSON 抓取。多轮问答可以按模型的工具调用能力读取网页，配置高德密钥后也可使用天气和地理编码工具。

阅读报告时，可结合原文摘录、适用条件和系统给出的内容支持状态复核结论。

## 技术与依赖

依赖版本和配置默认值见仓库清单。[后端 POM](rag/pom.xml) · [前端依赖](web/package.json) · [前端锁定文件](web/package-lock.json) · [Compose 配置](compose.yaml) · [后端默认配置](rag/src/main/resources/application.properties) · [本机版配置](rag/src/main/resources/application-native-desktop.properties)

| 用途 | 当前技术 |
| --- | --- |
| 后端 | Java 21、Spring Boot 4.1.1、Spring AI 2.0.0、Maven |
| 前端 | Vue 3、TypeScript、Vite 6、Lucide 图标 |
| 文档解析与 PDF | Apache POI 5.5.1、PDFBox 3.0.7、随应用打包的 Noto Sans SC 字体 |
| 持久化 | PostgreSQL 17、Spring Data JPA、Flyway |
| 检索 | Web 和 Windows Docker 版使用 Milvus，Windows 本机版使用 pgvector。支持 PostgreSQL 全文检索、Jieba 分词和 RRF |
| 模型接口 | OpenAI 兼容协议，默认配置面向 LM Studio |
| 扫描 PDF | PaddleOCR PP-StructureV3，按运行方式部署 |
| Milvus 依赖 | etcd 和 MinIO，由 Compose 一并启动 |
| 验证 | JUnit、Mockito、Testcontainers、前端 Node 测试与类型检查。报告质量评估可使用 Python 和 pypdf |

Compose 在容器中构建并运行前后端。宿主机开发使用本机安装的 Java、Maven 和 Node.js/npm。CI 使用 Java 21 和 Node.js 22，后端 Docker 构建使用 Maven 3.9 系列镜像。[CI 配置](.github/workflows/fast-ci.yml) · [后端 Dockerfile](Dockerfile)

## Windows 桌面版

两个 Windows 安装包都使用 Roch 工作台，可在应用内配置模型和报告输出目录。

| 版本 | 安装包 | 数据与启动入口 | 指南 |
| --- | --- | --- | --- |
| 本机版（Windows x64） | `Roch-Native-Setup.exe` | PostgreSQL 和 pgvector 在 Windows 本机运行。数据在 `%LOCALAPPDATA%\RochNative`，从开始菜单的 **Roch Native** 打开 | [本机版指南](WINDOWS-NATIVE.md) |
| Docker 版 | `Roch-Setup.exe` | Docker Desktop 运行 PostgreSQL 和 Milvus。应用数据在 `%LOCALAPPDATA%\Roch`，索引和会话在专用 Docker 卷，从开始菜单的 **Roch** 打开 | [Docker 版桌面指南](WINDOWS.md) |

本机版安装时使用仅含 ASCII 字符的安装路径。向导可以复用本机 LM Studio 或 llmster，也可在线安装 llmster。默认启用扫描 PDF 识别，向导会下载所需权重。两个版本各有独立的文档、会话和报告，已有 Docker 版的知识库可继续从 **Roch** 打开。[本机版安装与数据说明](WINDOWS-NATIVE.md)

在 Windows x64 上可用同一个脚本构建两个安装包，默认产物目录分别为 `dist/windows-native` 和 `dist/windows`。本机版还需要用于编译 pgvector 的 Visual C++ x64 工具链。[构建脚本](scripts/build-windows.ps1) · [本机组件构建脚本](scripts/stage-windows-native.ps1)

```powershell
.\scripts\build-windows.ps1 -JavaHome $env:JAVA_HOME -Native
.\scripts\build-windows.ps1 -JavaHome $env:JAVA_HOME
```

## Compose 一键部署

需要 Docker Engine 或 Docker Desktop、支持 `up --wait` 的 Compose，以及可从容器访问的 OpenAI 兼容模型服务。先按[模型服务说明](#准备模型服务)加载生成和嵌入模型，首次构建需要能下载镜像及 Maven、npm 依赖。以下命令在仓库根目录执行。

```bash
cp .env.example .env   # Windows PowerShell 使用 Copy-Item .env.example .env
# 编辑 .env，填写 POSTGRES_PASSWORD、MINIO_ACCESS_KEY、MINIO_SECRET_KEY
docker compose up -d --build --wait --wait-timeout 300
```

在 Docker Desktop 上，后端默认访问 `http://host.docker.internal:1234/v1`。其他环境在 `.env` 中把 `ROCH_MODEL_BASE_URL` 设为容器可访问的服务地址，按需填写 `ROCH_MODEL_API_KEY`、`ROCH_CHAT_MODEL` 和 `ROCH_EMBEDDING_MODEL`。更换向量模型时，应同时核对 `ROCH_EMBEDDING_DIMENSION` 和 `ROCH_MILVUS_COLLECTION`。配置修改后重新执行启动命令，使容器应用新环境变量。

使用本机 LM Studio 时，可以运行 `docker compose exec rag wget -qO- http://host.docker.internal:1234/v1/models` 检查容器能否看到模型。如果容器访问不到，检查 LM Studio 的服务监听地址和防火墙。需要开启 [Serve on Local Network](https://lmstudio.ai/docs/developer/core/server/serve-on-network) 时，按网络范围配置访问控制。

打开 `http://127.0.0.1:8088`。Compose 默认将 Web 端口绑定到本机回环地址，前端从同一地址访问 `/api`。端口冲突时设置 `ROCH_WEB_PORT`。`docker compose ps` 可检查各服务是否健康，`docker compose logs --tail=100 rag web postgres standalone etcd minio` 可查看启动失败原因。启动健康检查覆盖应用和数据服务，模型调用通过下列导入和生成步骤验证。[Compose 配置](compose.yaml)

### 验收一次完整操作

1. 打开「导入文档」，选择一份包含几段文字的合成 TXT，点击「开始导入」，确认页面显示已建立切片。
2. 打开「总结 / 报告」，选择这份文档，填写生成指令并创建任务，等待报告显示「已完成」。
3. 在「导出与下载」点击「下载」，打开 PDF 核对正文。可在同一个 Compose 项目执行 `docker compose down` 后重新启动，核对原件和同一任务的 PDF 仍可下载。

用干净数据验收时，复制 `.env.example` 生成独立验收配置，填写新凭据，将 `DOCKER_VOLUME_DIRECTORY` 指向新目录并指定空闲的 Web 端口。启动和停止时都传入同一个 `--env-file` 和 `-p` 项目名。项目名决定应用卷 `app-data` 的归属，`DOCKER_VOLUME_DIRECTORY` 决定数据库和向量库的目录。

`docker compose down` 停止并移除容器，保留数据。已有宿主机部署切换到 Compose 前，先备份数据库、原件与报告，并在隔离环境验证文件迁移。将原件和报告复制到 `app-data` 中对应目录后，已保存的报告结果可用于重新导出 PDF。如果旧 PDF 链接指向宿主机绝对路径，重新导出后从「导出与下载」列表下载新文件。

## 宿主机开发

以下命令在宿主机运行前后端，使用 Docker 启动数据依赖。命令默认从项目根目录执行。

### 获取代码与准备配置

```bash
git clone https://github.com/cwnk256/Roch.git
cd Roch
git switch main
java -version
mvn -version
node --version
docker compose version
```

在项目根目录创建 `.env`，填写自己的凭据。下列值是待替换示例，不能直接用作部署密码。

```dotenv
POSTGRES_PASSWORD='replace_with_your_database_password'
MINIO_ACCESS_KEY='replace_with_your_minio_user'
MINIO_SECRET_KEY='replace_with_your_minio_password'
DOCKER_VOLUME_DIRECTORY=.
```

Compose 会读取根目录 `.env`。Spring Boot 不会自动把这个文件加载成环境变量，启动后端时需要单独设置数据库密码等变量。`.env` 已由 `.gitignore` 排除。

如果使用已有数据，沿用原数据库密码、MinIO 凭据和卷目录。修改 `DOCKER_VOLUME_DIRECTORY` 会让容器读取另一个目录，可能表现为资料库为空。更改初始化用的 `POSTGRES_PASSWORD` 也不会自动修改已有 PostgreSQL 用户的密码。

### 启动 PostgreSQL 与向量库

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d --wait postgres standalone
docker compose -f compose.yaml -f compose.dev.yaml ps
```

等待 `postgres`、`etcd`、`minio`、`standalone` 健康后再启动宿主机应用。默认端口来自 [开发覆盖配置](compose.dev.yaml)。

| 服务 | 宿主机入口 |
| --- | --- |
| PostgreSQL | `127.0.0.1:5432`，数据库与用户均为 `roch` |
| Milvus | `127.0.0.1:19530` |
| Milvus HTTP/健康检查 | `127.0.0.1:29091` |
| MinIO 对象接口 | `127.0.0.1:29000` |
| MinIO 控制台 | `127.0.0.1:29001` |

检查依赖失败时使用 `docker compose logs --tail=100 postgres standalone etcd minio`。这些日志可能含环境或错误信息，分享前应检查敏感内容。

Compose 默认使用 `milvusdb/milvus:v3.0.1`。如部署网络需要镜像代理，可用 `ROCH_MILVUS_IMAGE` 指定可访问的同版本镜像。

### 可选服务 · 扫描 PDF OCR

从现有「导入文档」页面上传原始 PDF。带可用文字的普通 PDF 直接导入，扫描页与混合页中的扫描区域进入后台识别。任务展示排队、物理页识别进度、索引和失败状态，失败后可从同一任务重试。

以下命令用于后端直接运行在宿主机的场景。默认 Web Compose 环境的 OCR 处于关闭状态。首次构建需要下载镜像、依赖和带固定校验值的模型，识别时使用镜像内预置模型。[OCR 构建与协议](ocr/README.md)

```bash
docker compose -f compose.ocr.yaml config --quiet
docker compose -f compose.ocr.yaml up -d --build --wait
curl http://127.0.0.1:18765/health
```

健康检查返回 `{"status":"ready"}` 后，在启动或重启后端前设置 `RAG_OCR_ENABLED=true`。服务通过本机回环地址接收渲染页。后续嵌入和报告生成配置本机模型服务时，识别出的文本也留在本机。端口冲突时设置 `ROCH_OCR_PORT`，并同步设置后端的 `RAG_OCR_BASE_URL`。常规文字 PDF 可在 OCR 关闭时导入。也可用本机 OCRmyPDF 制作带文字层的副本再上传，扫描表格的行列关系需单独核对。[OCRmyPDF 用法](https://ocrmypdf.readthedocs.io/en/stable/cookbook.html)

调用方可在 `POST /api/documents/pdf` 上加 `?ocr=auto` 启用检测。普通 PDF 响应沿用原格式。需要识别时返回 HTTP 202 和 `jobId`，使用 `GET /api/documents/pdf-imports/{jobId}` 查询，使用 `POST /api/documents/pdf-imports/{jobId}/retry` 重试失败任务。

OCR 引文保留原始 PDF 的物理页，表格引文可打开原页并显示单元格区域。扫描表格的结构化结论由 `full-v2` 核验，行列、单位或置信度不足时需查看原页复核。全局默认检索策略仍为 `baseline`。

备份原件目录时一并保留文档的 `ocr/` 存档和已有报告。失败或排队中的上传字节暂存在 PostgreSQL，任务成功后释放。日志记录识别耗时、失败页与待复核数量。原件、OCR 存档和引用快照适用同一文档数据保留要求。

### 准备模型服务

在 LM Studio 中准备生成模型与嵌入模型，启用 OpenAI 兼容服务。应用当前配置使用：

| 配置 | 当前值 |
| --- | --- |
| 模型服务地址 | `http://localhost:1234/v1` |
| 生成模型标识 | `google/gemma-4-e4b` |
| 嵌入模型标识 | `text-embedding-bge-m3` |
| 向量维度 | `1024` |

可通过模型接口核对实际标识：

```bash
curl http://localhost:1234/v1/models
```

接口返回的模型 ID 必须与应用配置一致。报告生成依赖结构化输出，需验证所选生成模型能返回要求的结构。导入和检索依赖嵌入模型，两类模型都应能正常调用。

更换远程模型服务时，设置服务地址、真实 API Key 和模型 ID。如果生成与嵌入模型来自不同服务，应分别配置 `spring.ai.openai.chat.base-url`、`spring.ai.openai.embedding.base-url` 及对应的 `api-key`，并验证两个接口。

更换嵌入模型时，即使维度相同，新旧向量通常也不可直接比较。创建独立集合、设置匹配的 `embeddingDimension` 并重新索引原始资料；不要继续向旧集合混写。

### 启动后端

以下两组命令按操作系统任选一组。绝对目录来自当前项目路径，避免 Maven、IDEA 与 JAR 的工作目录差异导致原件或报告无法找到。

Linux / macOS 的 Bash：

```bash
# 仅加载自己创建并检查过的 .env
set -a
. ./.env
set +a

export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/roch'
export SPRING_DATASOURCE_USERNAME='roch'
export SPRING_AI_VECTORSTORE_MILVUS_COLLECTIONNAME='rag_docs'
export RAG_DOCUMENT_STORAGE_DIR="$PWD/data/documents"
export RAG_DOCUMENTTASK_OUTPUTDIR="$PWD/data/reports"
export SERVER_ADDRESS='127.0.0.1'

mvn -f rag/pom.xml clean package -DskipTests
java -jar rag/target/rag-0.0.1-SNAPSHOT.jar
```

Windows PowerShell：

```powershell
# 在项目根目录执行，密码需与 .env 中的 POSTGRES_PASSWORD 一致
$env:POSTGRES_PASSWORD = 'replace_with_your_database_password'
$env:SPRING_DATASOURCE_URL = 'jdbc:postgresql://127.0.0.1:5432/roch'
$env:SPRING_DATASOURCE_USERNAME = 'roch'
$env:SPRING_AI_VECTORSTORE_MILVUS_COLLECTIONNAME = 'rag_docs'
$env:RAG_DOCUMENT_STORAGE_DIR = Join-Path (Get-Location).Path 'data/documents'
$env:RAG_DOCUMENTTASK_OUTPUTDIR = Join-Path (Get-Location).Path 'data/reports'
$env:SERVER_ADDRESS = '127.0.0.1'

mvn -f rag/pom.xml clean package -DskipTests
java -jar rag/target/rag-0.0.1-SNAPSHOT.jar
```

JAR 文件名来自当前 `rag/pom.xml`，修改版本后使用构建实际产出的文件名。Flyway 在启动时执行仓库中的数据库迁移，JPA 按表结构校验。运行账号需要创建/迁移表的权限，文件目录需要可读写。

开发时也可用 `mvn -f rag/pom.xml spring-boot:run`，或在 IDEA 中启动 `RagApplication`，并在运行配置中设置同样的环境变量。

### 启动前端

打开另一个终端：

```bash
cd web
npm ci
npm run dev
```

访问 `http://localhost:5173`。开发代理默认将 `/api` 转发到 `http://localhost:8080`。实际地址以 Vite 启动输出为准。

后端端口改变时，启动前设置 `VITE_API_PROXY_TARGET`：

```bash
# Bash
VITE_API_PROXY_TARGET=http://127.0.0.1:8089 npm run dev
```

```powershell
# PowerShell
$env:VITE_API_PROXY_TARGET = 'http://127.0.0.1:8089'
npm run dev
```

### 完成部署验证

1. 请求 `GET http://localhost:8080/api/document-tasks/templates`，确认模板列表可读取。接口文档位于 `http://localhost:8080/doc.html`。
2. 在前端上传一份非扫描型 PDF 或 TXT，确认文档就绪、切片可查询；打开原件并核对内容。
3. 在「文件检索」查询原文信息，再在「多轮问答」围绕已导入内容提问并继续追问。
4. 创建分析报告，展开一条事实，核对文件、位置、摘录和支持判断，再下载 PDF。
5. 选择两份不同资料创建对比任务，检查两份文档各自的依据、缺失项和比较口径。
6. 调整引用样式并重新导出，确认报告事实和证据关系一致。
7. 等任务完成后重启应用，验证历史结果和下载可用。启动恢复会将遗留的 `PENDING`、`RUNNING` 任务标为 `FAILED / TASK_INTERRUPTED`。

## 服务器发布

### 发布前端与反向代理

在 `web/` 执行 `npm ci && npm run build`，将 `web/dist/` 发布到静态 Web 服务。前端 API 使用相对路径 `/api`，生产静态文件需要同源反向代理。开发用的 `VITE_API_PROXY_TARGET` 不会替生产 Web 服务配置代理。

下面是 Nginx 配置示例，示例网站目录为 `/srv/roch/web/dist`，后端在本机 `8080` 运行；路径、监听端口、域名和超时按部署环境调整：

```nginx
server {
    listen 80;
    server_name your-domain.example;
    root /srv/roch/web/dist;
    index index.html;
    client_max_body_size 51m;

    location / {
        try_files $uri $uri/ /index.html;
    }

    location /api/ {
        proxy_pass http://127.0.0.1:8080;
        proxy_http_version 1.1;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering off;
        proxy_cache off;
        proxy_read_timeout 600s;
    }
}
```

`proxy_pass` 保留 `/api` 前缀，`try_files` 使 `/reports` 等前端路由刷新后可访问。SSE 需要禁用代理缓冲；模型生成较慢时，还应协调代理超时、前端请求超时和模型服务超时。上述监听端口、网站目录及超时是配置示例，项目没有规定必须采用这些值。

将示例按实际路径与域名写入 Nginx 配置后，先运行 `nginx -t` 检查语法，再按部署环境的服务管理方式重新加载。正式发布时配置域名、证书和 HTTPS。

后端可交给 systemd 或部署环境的进程管理器运行，设置 Java 路径、启动目录、环境变量、运行账号及持久化目录权限。生产模型地址应指向后端可以访问的服务，`localhost` 始终表示后端所在机器或容器自身。

### 部署边界与运行保护

- 当前任务恢复和进度订阅按单实例运行设计。部署多个后端副本前，需要补充任务归属、租约或队列，以及跨实例的进度分发。
- 当前项目没有登录、租户隔离和文档访问权限体系。需要外部访问时，在网关配置身份认证、HTTPS 和访问控制，并限制网页抓取的可访问网络范围。
- 数据备份包含 PostgreSQL、向量库依赖卷、原文件和报告目录。JSON 结果中保存原文摘录，删除原件后报告快照仍可能包含这些内容，应按实际业务确定保留与访问规则。

## 需要按部署环境调整的配置

环境变量会覆盖配置文件。默认值或代码默认值见 [应用配置](rag/src/main/resources/application.properties)、[原件存储](rag/src/main/java/com/wuyunbin/rag/service/storage/LocalDocumentStorage.java)、[任务配置](rag/src/main/java/com/wuyunbin/rag/service/task/DocumentTaskProperties.java) 和 [检索配置](rag/src/main/java/com/wuyunbin/rag/retrieval/RetrievalProperties.java)。

| 配置项 | 当前默认或读取方式 | 何时调整 |
| --- | --- | --- |
| `spring.datasource.url / username / password` | `localhost:5432/roch`、`roch`、`POSTGRES_PASSWORD` | 数据库主机、库名、账号或密码变化 |
| `spring.ai.openai.base-url / api-key` | `http://localhost:1234/v1`、本地占位值 `lm-studio` | 模型主机、服务商或认证变化 |
| `spring.ai.openai.chat.model` | `google/gemma-4-e4b` | 选择生成模型，须与服务返回的 ID 一致 |
| `spring.ai.openai.embedding.model` | `text-embedding-bge-m3` | 选择嵌入模型，并规划集合与重建 |
| `spring.ai.vectorstore.milvus.client.host / port` | `localhost`、`19530` | Milvus 主机或端口变化 |
| `spring.ai.vectorstore.milvus.databaseName / collectionName` | `default`、`rag_docs` | 隔离环境或建立新索引 |
| `spring.ai.vectorstore.milvus.embeddingDimension` | `1024` | 与实际嵌入输出维度一致 |
| `spring.ai.vectorstore.milvus.initialize-schema` | `true` | 启动时创建集合，已有集合仍需兼容模型 |
| `server.address / server.port` | 本地部署示例限制 `127.0.0.1`，默认端口 `8080` | 对外监听、端口冲突或反向代理变化 |
| `rag.document.storage-dir` | `data/documents` | 原件及 OCR 存档，建议为部署实例指定绝对目录 |
| `rag.ocr.enabled / base-url` | `false / http://127.0.0.1:18765` | 按需开启扫描 PDF 导入，重启后生效 |
| `rag.ocr.render-dpi / page-timeout-seconds` | `200 / 180` | OCR 渲染分辨率与单页识别超时，重启后生效 |
| `rag.document-task.output-dir` | `data/reports` | 结果 JSON 与 PDF 的目录 |
| `rag.document-task.font-path` | `classpath:fonts/NotoSansSC-Regular.ttf` | 换字体时提供应用可读路径并验证中文导出 |
| `rag.document-task.max-context-chars` | `24000` | 协调模型上下文长度；它是字符预算，不是 token 数 |
| `rag.document-task.retrieval.strategy` | `baseline` | 文档任务的新建策略。重启后可选择 `hybrid-only`、`question-split`、`full` 或 `full-v2` 做隔离验收。已创建任务重试沿用保存的策略和预算 |
| `rag.retrieval.mode` | `vector` | 在 `vector / keyword / hybrid` 间切换并评测 |
| `rag.retrieval.rrf.k / vector-weight / keyword-weight` | `60 / 1.0 / 1.0` | 混合检索融合参数 |
| `rag.chat.rag.enabled / top-k / similarity-threshold` | `false / 8 / 0.35` | 问答是否默认检索、召回量与阈值 |
| `rag.chat.memory.max-messages` | `20` | 多轮上下文窗口 |
| `rag.chunking.pipeline-version / strategy` | `heading-aware-v2 / heading-aware-v1` | 策略变动后使用新版本重建 |
| `rag.chunking.similarity-threshold / min-chunk-size / max-chunk-size / embed-batch-size` | `0.35 / 50 / 1000 / 32` | 调整语义切片和嵌入批次，之后检查重建结果 |
| `rag.cleaning.enabled / lowercase / filter-toc` | 均为 `true` | 清洗、索引文本大小写和目录过滤 |
| `spring.servlet.multipart.max-file-size / max-request-size` | `50MB / 51MB` | 单个文件最多 50 MB，请求上限包含 multipart 表单开销。修改后重启后端，并同步代理的请求体上限 |
| `rag.page.engine / rag.page.firecrawl.api-key` | `auto`、`FIRECRAWL_API_KEY` 可为空 | 网页渲染与外部抓取需求 |
| `amap.geo.key / amap.weather.key` | `AMAP_GEO_KEY / AMAP_WEATHER_KEY`，默认空 | 启用高德工具 |
| `rag.retrieval.log.enabled / preview-chars` | `true / 0` | 检索日志和摘录预览，分享日志前检查敏感内容 |
| `rag.curl.storage-dir / rag.page.storage-dir` | `data/curl / data/pages_txt` | 外部抓取落盘位置 |

例如调整生成模型和 Milvus 主机，可在 Bash 启动前设置：

```bash
export SPRING_AI_OPENAI_CHAT_MODEL='your-loaded-model-id'
export SPRING_AI_VECTORSTORE_MILVUS_CLIENT_HOST='your-milvus-host'
```

填写服务 API Key 时通过运行环境或受控配置注入，避免把真实密钥写入版本库。模型名、文件路径和示例占位符需要替换成自己的值。

## 开发数据与业务数据切换

在仓库外保存自己的 `application-data-test.properties` 或 `application-data-old.properties`。启动前通过 `--spring.config.additional-location=file:/<绝对路径>/<配置文件>` 加载对应文件，并用 `--spring.profiles.active=data-test` 或 `--spring.profiles.active=data-old` 选择 Profile。在 IDEA 中也可以通过 Active profiles 选择 Profile，并在 Program arguments 中填写额外配置位置。

按环境分别设置 `spring.datasource.url`、`spring.ai.vectorstore.milvus.collectionName`、`rag.document.storage-dir` 和 `rag.document-task.output-dir`。Compose 只初始化 `roch` 数据库，测试库需单独创建并导入测试资料。切换 Profile 后重启后端，核对实际使用的数据库、集合、原件和报告目录。后端地址变化时重启前端开发代理。

## 常用接口

启动应用后以 OpenAPI 文档为准，接口声明位于 [控制器目录](rag/src/main/java/com/wuyunbin/rag/controller)。

| 用途 | 方法与路径 |
| --- | --- |
| TXT / Word / PDF / Excel 导入 | `POST /api/documents`、`POST /api/documents/word`、`POST /api/documents/pdf`、`POST /api/documents/excel`，文件字段 `file` |
| 文档列表、详情和切片 | `GET /api/documents`、`GET /api/documents/{documentId}`、`GET /api/documents/{documentId}/chunks` |
| 原件下载与 PDF 页预览 | `GET /api/documents/{documentId}/file`、`GET /api/documents/{documentId}/pdf-pages/{page}` |
| 检索 | `POST /api/documents/search`、`POST /api/documents/search-keywords` |
| 删除与重建 | `DELETE /api/documents/{documentId}`、`POST /api/documents/{documentId}/reindex` |
| 模板列表、创建任务、历史 | `GET /api/document-tasks/templates`、`POST /api/document-tasks`、`GET /api/document-tasks` |
| 详情、进度 SSE、结构化结果 | `GET /api/document-tasks/{taskId}`，后缀 `/events`、`/result` |
| 产物列表、下载指定文件 | `GET /api/document-tasks/{taskId}/artifacts`、`GET /api/document-tasks/{taskId}/artifacts/{artifactId}` |
| 重试、重新导出、兼容 PDF 下载 | `POST /api/document-tasks/{taskId}/retry`、`POST /api/document-tasks/{taskId}/artifacts/pdf`、`GET /api/document-tasks/{taskId}/file` |
| 重试指定文档的事实提取 | `POST /api/document-tasks/{taskId}/comparison-retries/{documentId}`，返回 HTTP 202 和新任务 |
| 多轮问答与流式输出 | `POST /api/chat/multi-turn`、`POST /api/chat/multi-turn/stream` |
| 会话列表与创建 | `GET /api/chat/conversations`、`POST /api/chat/conversations` |
| 会话消息、清空与删除 | `GET /api/chat/conversations/{id}/messages`、`DELETE /api/chat/conversations/{id}`、`DELETE /api/chat/conversations/{id}/delete` |
| JSON 抓取、列表、网页提取 | `POST /api/curl`、`GET /api/curl/files`、`POST /api/curl/page` |
| 检索日志 | `GET /api/retrieval-logs`、`GET /api/retrieval-logs/{logId}` |

多轮问答的请求体使用 `message`。首次提问可省略 `conversationId`，随后使用返回的会话 ID 继续提问。API 客户端可传 `"ragEnabled": true` 启用知识库检索。网页旧入口 `/chat` 会跳转到 `/conversation`。[问答控制器](rag/src/main/java/com/wuyunbin/rag/controller/MultiTurnChatController.java) · [前端路由](web/src/router.ts)

下例演示创建对比任务。将示例文档 ID 换成实际导入结果。

```json
{
  "type": "COMPARE",
  "documentIds": ["实际文档ID-A", "实际文档ID-B"],
  "instruction": "比较维护周期和预算，保留双方来源并说明口径。",
  "templateId": "COMPARISON",
  "templateVersion": "1",
  "sections": [
    {"sectionId": "matrix", "instruction": ""},
    {"sectionId": "differences", "instruction": "重点核对适用条件。"},
    {"sectionId": "conflicts", "instruction": ""}
  ],
  "comparisonDimensions": ["校准周期", "预算与支出"],
  "exportOptions": {
    "citationStyle": "NUMBERED",
    "includeToc": true,
    "includeEvidenceAppendix": true
  }
}
```

`sections` 数组就是生成顺序，必选章节必须保留。模板 ID、版本、章节标识应先从模板列表接口读取。比较预算由 [ComparisonLimits](rag/src/main/java/com/wuyunbin/rag/service/task/ComparisonLimits.java) 校验，当前最多选择 6 份文档、6 个维度，组合数最多为 24。

重新导出时，将 `exportOptions` 对象直接作为 `POST /api/document-tasks/{taskId}/artifacts/pdf` 的请求体。导出响应和资产列表包含每份 PDF 实际应用的 `exportOptions`，旧资产缺少该记录时该字段为 `null`。历史 v1 结果只有章节来源；新生成 v2 结果保存逐条事实、引文快照和冻结配置。

## 数据持久化、备份与升级

| 数据 | 位置或用途 |
| --- | --- |
| PostgreSQL 卷 | `volumes/postgres`，任务、配置、会话、切片及结果/产物登记 |
| 向量库依赖卷 | `volumes/etcd`、`volumes/minio`、`volumes/milvus` |
| 原件 | `rag.document.storage-dir` 指定目录，按文档 ID 保存 |
| 报告 | `rag.document-task.output-dir` 指定目录，包含任务结果 JSON 与 PDF |
| 检索日志 | 文件及内存缓冲；缓冲中的查询结果在进程重启后失效 |

数据库和向量库目录相对于 `DOCKER_VOLUME_DIRECTORY`。Compose 的项目级 `app-data` 卷挂载到后端的 `/app/data`，原件和报告分别位于其中的 `documents` 和 `reports`。宿主机运行时，原件和报告的默认相对路径取决于应用工作目录，部署时应固定绝对路径。

备份或迁移前停止写入，记录代码、模型、配置及数据库版本。PostgreSQL 可用逻辑备份导出，例如：

```bash
docker compose exec postgres pg_dump -U roch -d roch -Fc -f /tmp/roch.dump
docker compose cp postgres:/tmp/roch.dump ./roch.dump
```

备份文件可能含原文与业务资料，请存到受控备份位置。向量库依赖目录应按一致的停写/停机窗口备份，原件和报告目录同时保存。恢复到隔离环境后，先检查记录数、原件、检索和 PDF 下载，再切换业务入口。

升级应用前备份数据库，保留 Flyway 迁移历史。迁移失败应按错误定位处理，直接删除数据库或迁移历史可能丢失资料和结构记录。修改解析或嵌入配置后，使用原件执行重新索引，并核对旧报告快照仍可读取。

PDF 切片现在会继承上页的章节层级。要修复旧 PDF 的跨页章节筛选，可用原件重新导入或在文档列表中点击「重新索引」。重建后检查章节筛选能找到跨页正文，并核对引用的页码。旧报告仍可按生成时保存的证据快照读取和重新导出。

## 测试与排查

### PR 快速检查

本地和 GitHub Actions 都从仓库根目录运行同一个入口。首次运行或更新前端锁文件后先安装依赖。

```bash
npm --prefix web ci
node scripts/verify-fast.mjs
```

入口依次运行 Maven 单元测试、前端 `npm test` 和 `npm run build`。Maven 的 `fast-ci` profile 排除依赖数据库、Docker、真实模型或外部 API 的测试。新增集成测试使用 `*IntegrationTest` 类名，方便在完整套件中运行。每个 PR 都会运行 `Roch fast CI`。

### 完整测试

后端测试中既有纯单元测试，也有 PostgreSQL Testcontainers 和真实 Milvus 集成测试。先运行 Docker 与 Compose 依赖，并给普通 Spring Boot 测试指定隔离数据库及向量集合；测试不会替你创建这个常规数据库。

例如先创建测试库，再在 Bash 中设置环境：

```bash
docker compose exec postgres createdb -U roch roch_suite

export POSTGRES_PASSWORD='与数据库一致的实际密码'
export SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/roch_suite'
export SPRING_AI_VECTORSTORE_MILVUS_COLLECTIONNAME='roch_suite'
mvn -f rag/pom.xml test

cd web
npm ci
npm test
npm run build
```

若测试库已存在，省略 `createdb`。高德在线测试仅在提供相应密钥时启用；真实模型反例验收需显式设置 `ROCH_TRACE_MODEL_ACCEPTANCE=true`，并先按测试要求导入验收样本。这些跳过项应在 review 中单独记录。

- 启动报数据库认证失败时，核对后端环境变量与已有数据库用户密码；检查是否错误启用了本机开发 Profile。
- 嵌入维度报错时，核对模型实际输出、应用 `embeddingDimension` 与已存在集合的维度。
- 任务长时间生成或结构化输出解析失败时，检查模型是否加载、模型 ID、上下文预算和模型服务日志。
- 页面能打开但 `/api` 请求失败时，核对开发代理或生产反向代理的地址与前缀。
- 原件、历史结果或 PDF 不可用时，检查存储挂载、工作目录、权限及数据库登记的文件路径。
- Docker Desktop 启动失败时，可用 `docker --context desktop-linux info` 检查 Linux 引擎状态，并查看 Docker Desktop 日志。

## 仓库入口

- `rag/` — 后端 Maven 模块、迁移、提示词和测试。
- `web/` — 前端工作台与构建配置。
- `desktop/` — Windows 启动器与两个版本的安装包配置。
- `ocr/` — 扫描 PDF 识别服务、模型清单与协议说明。
- `compose.yaml` — 前端、后端、PostgreSQL 与向量库的一键部署。
- `compose.dev.yaml` — 宿主机开发所需的数据服务端口。
- `scripts/trace_report_acceptance.py` — 隔离环境的上传、生成、重建和重导出验收。
- `scripts/trace_report_quality.py` — 按人工标注核对原文定位、事实覆盖和结构化比较结果。
- `scripts/trace_report_release_gate.py` — 使用冻结样本验证有据事实覆盖、引文定位、对比结论和延迟。
- 用 `run --variant full-v2` 分别记录修改前后的三轮结果，并在两次运行中使用相同的样本和模型。用 `compare-revisions --before-output <基线目录> --before-variant full-v2 --output <候选目录>` 比较结果。传入 `--latency-reference-output <原发布基线目录>` 可继续使用归档的 `full` 短文延迟作门槛。试卷复测在两次运行和比较命令中都传入 `--corpus exam-check=<冻结试卷样本目录>`。
- 扩样门槛按三轮中位数计算，分析报告至少通过 9/12 条，对比事实至少通过 10/13 条，对比结论类别和理由均正确至少 4/7 项。三轮合计引文定位率须至少 95%，所有支持事实关联的引文都须可独立定位。
- `rag/src/test/resources/traceability/` — 合成验收资料及标注。

脚本支持 `--help`。在独立 Python 环境中安装质量评估依赖后，可查看参数：

```bash
python -m pip install pypdf python-docx openpyxl
python scripts/trace_report_acceptance.py --help
python scripts/trace_report_quality.py --help
```

执行时记录任务 ID、模型与输入文件，避免把有限样本指标当成通用准确率承诺。
