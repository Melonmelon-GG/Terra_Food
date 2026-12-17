# 长期记忆清理工具

当前聊天链路已停用长期记忆读写。V31 为删除 outbox 表增加了租约与重试上限机制，配套脚本 `ops/memory_deletion.py` 默认以只读统计模式运行，传入 `--execute` 时每次至多处理一个批次。

## 使用约定

- 执行 `--execute` 前须先停止当前 Compose 项目中的全部 `agent-api` 写入实例；工具会在领取租约和标记完成前检查并拦截冲突写入者。
- 删除按不可复用 `subject_id`（UUID）过滤，若该账号仍存在于账号表则拒绝删除。
- 外部向量删除后执行 Strong 一致性查询确认无残留，再完成租约标记；失败后延迟 5 分钟重试，累计 8 次进入 `FAILED`。

```sh
python3 ops/memory_deletion.py --mysql-container PROJECT-mysql-1 \
  --agent-project PROJECT --milvus-url http://VERIFIED-MILVUS:19530
# 确认停止写入实例后追加 --execute 执行批处理
```

`MILVUS_TOKEN` 通过环境变量提供，不写入命令行参数或日志。
