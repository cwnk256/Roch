# Docker 部署说明

先启动可从容器访问的模型服务，并将 [.env.example](.env.example) 复制为 `.env`，填写数据库和 MinIO 凭据。然后从仓库根目录启动前端、后端与数据服务。

```bash
docker compose up -d --build --wait --wait-timeout 300
```

打开 `http://127.0.0.1:8088`。模型配置、隔离验收、数据迁移和排查方法见 [Compose 一键部署](README.md#compose-一键部署)。

需要直接在宿主机运行前后端时，用开发配置启动依赖。具体步骤见 [宿主机开发](README.md#宿主机开发)。

```bash
docker compose -f compose.yaml -f compose.dev.yaml up -d --wait postgres standalone
```
