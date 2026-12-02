# Roch · Document Analysis and Traceable Reports

[简体中文](README.md)

Roch builds a searchable knowledge base from documents and extracted web pages. It supports multi-turn Q&A, summaries, analysis reports, and document comparisons. In a report, you can open the source file, location, and excerpt for a claim and review how closely the source supports it.

## What you can do

- Drag in or select multiple TXT, DOCX, PDF, XLSX, or XLS files. Browse their indexed text and use vector, keyword, or hybrid search. With OCR enabled, Roch can index scanned PDF pages and highlight cited areas when coordinates are available.
- Start or resume a Q&A conversation. The workbench streams answers and renders Markdown, including lists, tables, and code blocks.
- Extract web pages as Markdown. Download a TXT file or import it into the knowledge base using the same editable filename. The default engine uses Jsoup and can fall back to Firecrawl when configured.
- Generate a summary, an analysis report, or a comparison across selected documents. Examine evidence by claim, retry failed comparison extraction for a specific document, and export a PDF. Re-export reads the saved report and lets you choose citation style, a table of contents, and an evidence appendix.

The workbench screenshots use synthetic data. [Interface walkthrough](README.md#界面演示)

## Run on Windows

| Edition | Installer | Storage and setup guide |
| --- | --- | --- |
| Native (Windows x64) | `Roch-Native-Setup.exe` | Runs PostgreSQL, pgvector, and optional OCR on Windows. Opens from **Roch Native** and stores data under `%LOCALAPPDATA%\RochNative`. [Native guide](WINDOWS-NATIVE.md) |
| Docker Desktop | `Roch-Setup.exe` | Runs PostgreSQL and Milvus in Docker. Opens from **Roch** and uses dedicated Docker volumes plus `%LOCALAPPDATA%\Roch`. [Docker Desktop guide](WINDOWS.md) |

The editions have separate knowledge bases, conversations, and reports. The native installer can reuse LM Studio or llmster and can provision llmster when needed. [Build either installer from source](README.md#windows-桌面版)

## Run the web app with Compose

Install Docker with a Compose version that supports `up --wait`. Start an OpenAI-compatible model server reachable by the containers and load a generation model and an embedding model. [Model setup and configuration](README.md#准备模型服务)

```bash
git clone --branch main https://github.com/cwnk256/Roch.git
cd Roch
cp .env.example .env
```

In PowerShell, use `Copy-Item .env.example .env` for the copy step. Fill in `POSTGRES_PASSWORD`, `MINIO_ACCESS_KEY`, and `MINIO_SECRET_KEY`. The default model URL is `http://host.docker.internal:1234/v1`. Set `ROCH_MODEL_BASE_URL`, `ROCH_CHAT_MODEL`, and `ROCH_EMBEDDING_MODEL` in `.env` when using a different endpoint or different model IDs. Check `ROCH_EMBEDDING_DIMENSION` and `ROCH_MILVUS_COLLECTION` before changing the embedding model. [Compose environment template](.env.example) · [Compose services and defaults](compose.yaml)

```bash
docker compose up -d --build --wait --wait-timeout 300
docker compose ps
```

Open `http://127.0.0.1:8088`. Upload a sample TXT file, create a summary in the reports workspace, open its evidence, and download the PDF. For an isolated setup or a migration, follow the deployment and storage instructions. [Compose deployment](README.md#compose-一键部署) · [Data and backups](README.md#数据持久化备份与升级)

## Develop from source

The backend is in `rag/` (Java, Maven, Spring Boot, Spring AI), the Vue and TypeScript workbench is in `web/`, and the Windows launcher and installer configuration are in `desktop/`. For host development, use Compose to start the data services and configure the API and Vite in separate terminals. The CI workflow uses Java 21 and Node.js 22. [Host development](README.md#宿主机开发) · [CI workflow](.github/workflows/fast-ci.yml)

From the repository root, install frontend dependencies and run the same fast checks as the pull-request workflow.

```bash
npm --prefix web ci
node scripts/verify-fast.mjs
```

For the full Maven test suite, prepare isolated PostgreSQL and Milvus configuration. [Full test setup](README.md#完整测试)

## API

When running the backend directly, open `http://localhost:8080/doc.html` for the OpenAPI UI. Some common entry points are listed below. [Controller source](rag/src/main/java/com/wuyunbin/rag/controller) · [API details](README.md#常用接口)

| Action | Endpoint |
| --- | --- |
| List or import documents | `GET /api/documents`, `POST /api/documents` (TXT), `POST /api/documents/word`, `POST /api/documents/pdf`, `POST /api/documents/excel` |
| Search the knowledge base | `POST /api/documents/search`, `POST /api/documents/search-keywords` |
| Send a chat message | `POST /api/chat/multi-turn`, `POST /api/chat/multi-turn/stream` (SSE) |
| List or create conversations | `GET /api/chat/conversations`, `POST /api/chat/conversations` |
| Browse templates or create a report task | `GET /api/document-tasks/templates`, `POST /api/document-tasks` |
| Read a finished report or export another PDF | `GET /api/document-tasks/{taskId}/result`, `POST /api/document-tasks/{taskId}/artifacts/pdf` |
| Extract a web page | `POST /api/curl/page` |

For chat, send `message` and use the returned `conversationId` for follow-up messages. Set `ragEnabled` to `true` when the request should search the knowledge base.
