# CAP-104 测试用例批量导入器

把 JSON 导入包批量写入 Dev-Mind 的「项目 → 模块 → 套件 → 用例」和测试资产库。
导入器只使用现有 REST API，纯 Python 标准库，无第三方依赖。

- 导入规范：[docs/design/CAP-104-batch-import-spec.md](../../docs/design/CAP-104-batch-import-spec.md)
- JSON Schema：[bundle.schema.json](bundle.schema.json)
- 实现：[import_cases.py](import_cases.py)

## 快速开始

```bash
# 1. 离线校验导入包
python tools/test-import/import_cases.py path/to/bundle.json --validate-only

# 2. 预览服务端计划（只读）
DEVMIND_PASSWORD='***' python tools/test-import/import_cases.py path/to/bundle.json \
  --base http://127.0.0.1:8080 --dry-run

# 3. 正式导入并评审
DEVMIND_PASSWORD='***' python tools/test-import/import_cases.py path/to/bundle.json \
  --base http://127.0.0.1:8080 --review

# 4. 重复执行验证幂等
DEVMIND_PASSWORD='***' python tools/test-import/import_cases.py path/to/bundle.json \
  --base http://127.0.0.1:8080 --review
```

登录也可用 `DEVMIND_TOKEN`（已有 Bearer token）或 `--username/--password`。
报告默认写到 `tmp/test-import/`，包含动作、ID、警告与错误摘要，不含请求/响应正文。

## 关键规则

- **幂等身份**：项目按 id/name；模块/套件按项目内名称；资产按 `name+role`（SHA-256 必须一致）；
  用例按项目内 `caseKey`。
- **评审默认关闭**：只有 `--review` 才应用 bundle 声明的 `APPROVED/REJECTED/DEPRECATED`。
- **程序型用例**：`command.contractVersion="1"` + `source.asset` 引用 PROGRAM 资产；
  资产先上传并评审，再创建用例，且 `command` 必须调用程序入口脚本。
- **密钥零入库**：bundle 不能放密码/token/Cookie/SASL JAAS；导入器会拒绝疑似密钥的 env/header/param 键。
  程序运行所需密钥由执行节点宿主环境提供。
- **不删除、不迁移**：已有实体只复用/更新；`caseKey` 和套件归属不可变，冲突时失败并提示人工处理。
- **不涉及权重/评分**：规范与导入器均不读写指标权重或分值。

## 测试

```bash
python tools/test-import/tests/test_import_cases.py -v
```
