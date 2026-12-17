# Terra Food 运维工具说明

本目录包含镜像构建、发布编排、自动更新、备份恢复与外部探针工具。所有工具默认采用只读或预览模式，显式传入 `--execute` 才执行实际写入或容器替换。

## 构建与发布

自动更新与日常发布入口见 [AUTO_UPDATE.md](AUTO_UPDATE.md)。

1. **准备镜像**：
   ```sh
   python3 ops/release.py prepare --repo PATH --revision COMMIT \
     --manifest PRIVATE/prepared.json --frontend-config PRIVATE/frontend.json
   ```
   同时构建 `backend`、`web` 和 `agent` 镜像，生成不可变镜像摘要与前端配置指纹。

2. **预览与执行发布**：
   先运行不带 `--execute` 的 `apply` 校验 Compose、运行环境与四项服务内部凭据（`AGENT_INTERNAL_TOKEN`、`MCP_INTERNAL_TOKEN`、`MCP_BACKEND_TOKEN`、`AGENT_CONTEXT_SECRET`，均需至少 32 字符），确认无误后再加 `--execute` 滚动替换容器。

3. **运行配置摸查**：
   ```sh
   python3 ops/audit_configuration.py --config /etc/terrafood-update.json
   ```

## 数据与图片维护

- 数据库迁移为 Flyway 增量脚本（`V1`–`V31`）；历史归属隔离记录保留于数据库表中。
- 长期记忆维护边界见 [MEMORY_DELETION.md](MEMORY_DELETION.md)。
- 图片派生与清理维护入口：
  ```sh
  java -Dloader.main=com.dayan.food.image.ImageMaintenance -cp app.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher --dry-run
  ```
  确认输出后可传入 `--apply`（支持 `IMAGE_AFTER` 游标分批）。

## 备份与恢复

- `backup.py`：导出一致性 MySQL 快照与不可变上传目录副本，生成加密归档及独立 HMAC 校验文件（备份目录权限须为 `0700`，口令文件 `0600` 且与备份介质分开保管）。
- `restore_verify.py`：校验 HMAC 后解密至全新目录，不覆盖既有数据。

## 测试

```sh
python3 -m unittest discover -s ops/tests -v
```
