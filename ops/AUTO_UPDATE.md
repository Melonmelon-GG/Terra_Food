# 自动更新与配置契约

`auto_update.py` 配合 `release.py` 跟随上游 `main` 执行可核验更新。源码同步、镜像构建、实际部署分别记录，任一阶段失败均保留上一版运行清单并在下次执行时重试。

## 私有配置格式（仓库外保存）

```json
{
  "repo": "/srv/terrafood",
  "remote": "origin",
  "branch": "main",
  "state": "/var/lib/terrafood-update",
  "lock": "/run/lock/terrafood-update.lock",
  "compose": "/srv/terrafood/deploy/docker-compose.json",
  "env_file": "/srv/terrafood/.env",
  "frontend_config": "/etc/terrafood/frontend.json",
  "project": "terrafood",
  "health_url": "http://127.0.0.1:8180",
  "build_root": "/srv/terrafood-build"
}
```

- **权限要求**：`state` 目录 `0700`；`env_file` 与 `frontend_config` 文件 `0600`。
- **后端与 Agent 凭据（`env_file`）**：须为字面值（不允许未展开 `$` 插值），包含 `AGENT_INTERNAL_TOKEN`、`MCP_INTERNAL_TOKEN`、`MCP_BACKEND_TOKEN`、`AGENT_CONTEXT_SECRET`（四个不同且各 ≥32 字符），以及 `OPENAI_API_KEY`、`OPENAI_BASE_URL`、`AGENT_MODEL`。
- **前端构建配置（`frontend_config`）**：参考 `ops/frontend-config.example.json`。仅允许 `schema`、`map_provider`（`tianditu` 或 `osm`）、`tianditu_key`、`api_base_url`（同源路径）。构建时通过 BuildKit secret 注入，并生成 `/.well-known/terrafood-build.json` 供部署后校验。
- **反代模板（`proxy_gateway` / `proxy_config`）**：若配置网关地址，每次部署从目标提交的 `performance/nginx.conf` 注入 `set_real_ip_from` 与 `CF-Connecting-IP`；模板必须保留一处 `    listen 80;` 且不含 `real_ip_header`。
- **热修复祖先保护（`required_ancestor`）**：若配置了未合入热修复提交 SHA，在上游 `main` 包含该提交前返回 `AwaitingUpstreamHotfix` 并保持当前服务运行；合并后自动放行更新。

## 常用命令

```sh
# 只读状态检查
python3 ops/auto_update.py --config /etc/terrafood-update.json check

# 手动准备与发布
TERRA_RELEASE_BUILD_ROOT=/srv/terrafood-build python3 ops/release.py prepare \
  --frontend-config /etc/terrafood/frontend.json \
  --repo /srv/terrafood --revision FULL_COMMIT --manifest /var/lib/terrafood-update/prepared.json

python3 ops/release.py apply --manifest /var/lib/terrafood-update/prepared.json \
  --frontend-config /etc/terrafood/frontend.json \
  --compose /srv/terrafood/deploy/docker-compose.json --env-file /srv/terrafood/.env \
  --project terrafood --deployed /var/lib/terrafood-update/deployed.json --execute

# 自动更新器单次执行
python3 ops/auto_update.py --config /etc/terrafood-update.json run
```
