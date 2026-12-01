# CAP-104 测试用例批量导入规范（formatVersion=1）

> 适用版本：Dev-Mind CAP-104 测试资产与执行平台 v2。
> 工具入口：`tools/test-import/import_cases.py`。
> 机器可读 Schema：`tools/test-import/bundle.schema.json`。
> 本文定义导入包的字段、校验、幂等、评审与密钥边界；指标权重、评分、分值汇总不属于本规范。

## 1. 目标与边界

导入包是一个 JSON 文件，用来把一组「项目 → 模块 → 套件 → 用例」以及可选的测试资产（程序包/数据文件）
一次性写入 Dev-Mind。导入器只调用现有 CAP-104 REST API，不新增服务端接口，因此：

- 不需要改动数据库结构或权限模型；
- 导入后的模块、套件、用例、资产可以继续在现有页面中编辑、评审、编排方案和查看证据；
- 导入器是幂等的：同一个包重复执行不会重复创建模块、套件、资产或用例。

不在本规范范围内：

- 指标权重、评分规则、分值汇总、排名；
- 删除实体（导入器不删除任何模块、套件、用例或资产）；
- 用例跨套件迁移（`caseKey` 在全项目唯一，创建后不可改；套件归属不可通过导入修改）；
- 明文凭据分发。

## 2. 包结构与执行顺序

```text
bundle/
├── bundle.json
└── assets/
    └── kafka-probe-1.0.0.zip
```

- `bundle.json` 是唯一入口；`assets[].file` 必须是相对于该 JSON 所在目录的相对路径。
- 资产文件不允许通过 `..` 逃逸到导入包目录之外。
- 执行顺序固定为：项目 → 模块 → 资产上传/评审 → 套件创建/评审 → 用例创建/更新/评审。
  这样程序型用例在创建时引用的 PROGRAM 资产已经完成评审，满足服务端门禁。

最小示例：

```json
{
  "formatVersion": "1",
  "project": {
    "name": "Kafka POC 验证",
    "path": "D:/apusic/kafka-poc",
    "defaultBranch": "master",
    "tags": ["kafka", "poc"]
  },
  "modules": [
    {"key": "functional", "name": "功能测试", "sortNo": 10}
  ],
  "suites": [
    {"key": "basic", "name": "基础消息模型", "module": "functional", "kind": "api",
     "review": "APPROVED"}
  ],
  "cases": [
    {
      "caseKey": "KAFKA-HTTP-001",
      "suite": "basic",
      "title": "健康检查",
      "type": "HTTP",
      "priority": "P1",
      "tags": ["kafka", "smoke"],
      "assertions": [
        {"source": "HTTP_STATUS", "op": "EQUALS", "expected": "200"}
      ],
      "http": {"method": "GET", "path": "/health"},
      "source": {"kind": "MANUAL", "note": "示例"}
    }
  ]
}
```

## 3. 顶层字段

| 字段 | 必填 | 说明 |
|---|---|---|
| `formatVersion` | 是 | 固定字符串 `"1"` |
| `project` | 是 | 目标项目，见第 4 节 |
| `assets` | 否 | 资产数组，见第 5 节 |
| `modules` | 否 | 功能模块数组，见第 6 节 |
| `suites` | 否 | 套件数组，见第 6 节 |
| `cases` | 否 | 用例数组，见第 7 节 |
| `$schema` | 否 | 编辑器提示用，导入时忽略 |

所有对象都拒绝未知字段；需要保留来源信息（Excel 行号、原始指标项、达标值等）时使用 `case.metadata`。
`metadata` 不会发送到服务端，只用于生成器/审阅者追溯。

## 4. 项目

| 字段 | 必填 | 说明 |
|---|---|---|
| `id` | 二选一 | 复用已有项目 id；提供后不再按名称匹配 |
| `name` | 创建时必填 | 项目名称；按名称精确匹配已有项目 |
| `createIfMissing` | 否 | 默认 `true`；为 `false` 时找不到项目即失败 |
| `path` | 创建时必填 | 本地 git 仓库路径（服务端校验 `.git`） |
| `sourceType` | 否 | `LOCAL`（默认）/ `CLONE` |
| `remoteUrl` | CLONE 时必填 | 不允许包含用户名/密码 |
| `integrationId` | 否 | CLONE 使用的集成实例 |
| `defaultBranch` | 否 | 默认分支 |
| `tags` | 否 | 字符串数组 |
| `description` / `status` | 否 | 透传项目字段 |

匹配规则：

- 有 `id`：直接读取并复用；若同时提供 `name`，必须与已有项目名一致。
- 无 `id`：在 `/api/projects` 中按 `name` 精确匹配；同名多个则失败，要求改用 `id`。
- `--project-id` 可覆盖 bundle 的目标项目，便于同一包导入临时验证环境。

## 5. 资产

| 字段 | 必填 | 说明 |
|---|---|---|
| `key` | 是 | 包内唯一引用键，只能含字母数字 `._-` |
| `file` | 是 | 相对导入包目录的文件路径 |
| `name` | 是 | 资产名称（≤128），**同名同角色视为同一资产身份** |
| `role` | 否 | `PROGRAM` / `DATA`，默认 `DATA`；PROGRAM 必须是 ZIP |
| `note` | 否 | 资产说明（≤512） |
| `review` | 否 | `DRAFT`（默认）/ `APPROVED` / `REJECTED` |
| `reviewNote` | 否 | 评审备注；仅与 APPROVED/REJECTED 搭配 |

PROGRAM 资产会在离线阶段读取 ZIP 根目录的 `.devmind-program.json`，校验：

- `contractVersion` 为 `"1"`；
- `runtime` 属于 `JAVA/NATIVE/NODE/PYTHON/SHELL`；
- `entrypoint` 是包内相对路径且以 `.sh` / `.bash` 结尾。

资产幂等匹配使用 `name + role`：

- 找到且 SHA-256 一致：复用；
- 找到但 SHA-256 不一致：失败，提示把版本号写入 `name` 后重新导入；
- 未找到：上传。

评审状态只在显式传入 `--review` 时应用。PROGRAM 资产在被程序型用例引用前必须为 `APPROVED`；
导入器会先上传、再评审资产、最后创建用例，因此一个包即可完成「上传 + 评审 + 引用」。

## 6. 模块与套件

模块：

| 字段 | 必填 | 说明 |
|---|---|---|
| `key` | 是 | 包内唯一引用键 |
| `name` | 是 | 项目内唯一；按名称复用已有模块 |
| `description` / `tags` / `owner` / `sortNo` | 否 | 创建时透传 |

套件：

| 字段 | 必填 | 说明 |
|---|---|---|
| `key` | 是 | 包内唯一引用键 |
| `name` | 是 | 项目内唯一；按名称复用已有套件 |
| `module` | 是 | 引用模块 `key` |
| `kind` | 否 | `api`（默认）/ `smoke` |
| `owner` / `tags` | 否 | 创建时透传 |
| `review` | 否 | `DRAFT`（默认）/ `APPROVED` / `DEPRECATED` |
| `reviewNote` | 否 | 评审备注 |

已有套件不会被修改元数据；若已有套件归属模块与 bundle 不一致，导入失败（避免把用例导入错误模块）。
套件类型（`api/smoke`）创建后不可通过导入修改，不一致时给出警告。

## 7. 用例

用例条目 = `CaseSpec` + 包内路由信息（`suite`、`review`、`metadata`）。
`caseKey` 在项目内唯一，创建后不可修改。

| 字段 | 必填 | 说明 |
|---|---|---|
| `caseKey` | 是 | 字母数字 `._-`，≤128 |
| `suite` | 是 | 引用套件 `key` |
| `title` | 是 | ≤128 |
| `type` | 是 | `HTTP` / `COMMAND` / `MANUAL` |
| `priority` | 否 | 如 `P0/P1/P2` |
| `tags` | 否 | 字符串数组；单标签不含逗号，拼接后 ≤256 |
| `preconditions` / `steps` / `cleanup` | 否 | 字符串数组 |
| `assertions` | 否 | 断言数组，见 7.3 |
| `executor` | 否 | 执行位置、超时、重试、环境变量 |
| `http` / `command` / `manual` | 按类型 | 类型专属配置 |
| `source` | 否 | 来源：`MANUAL` / `ASSET` / `LEGACY` |
| `review` | 否 | `DRAFT`（默认）/ `APPROVED` / `DEPRECATED` |
| `reviewNote` | 否 | 评审备注 |
| `metadata` | 否 | 自由对象，仅本地追溯，不落库 |

### 7.1 执行器

```json
{
  "location": "NODE",
  "labels": ["linux"],
  "timeoutSec": 300,
  "retry": {"max": 1, "on": ["INFRA"]},
  "env": {"KAFKA_PROBE_MODE": "basic", "KAFKA_MESSAGE_COUNT": "1000"}
}
```

- `HTTP` 默认 `SERVER`，`COMMAND` 必须 `NODE`；
- `timeoutSec` 1~86400；
- `env` 会写入用例 spec 并在执行时注入进程环境，属于**可见配置**；
- `env` 中疑似密钥的键（password/secret/token/api-key/sasl-jaas 等）会被导入器直接拒绝。

### 7.2 三类用例

HTTP：

```json
{
  "type": "HTTP",
  "http": {
    "method": "GET",
    "path": "/api/health",
    "params": {"verbose": "true"},
    "headers": {"Accept": "application/json"},
    "body": null
  }
}
```

- `path` 不携带查询串，查询参数放 `params`；
- `headers` / `params` 的键命中凭据规则会被拒绝；`body` 不得包含明文凭据。

COMMAND（普通命令）：

```json
{
  "type": "COMMAND",
  "command": {"command": "bash check.sh", "workingDir": "scripts"},
  "source": {"kind": "ASSET", "assetId": 12}
}
```

程序契约 v1（CAP-104 附录 C）：

```json
{
  "type": "COMMAND",
  "assertions": [
    {"source": "EXIT_CODE", "op": "EQUALS", "expected": "0"}
  ],
  "executor": {
    "location": "NODE",
    "timeoutSec": 300,
    "env": {"KAFKA_PROBE_MODE": "basic"}
  },
  "command": {"command": "bash run.sh", "contractVersion": "1"},
  "source": {"kind": "ASSET", "asset": "kafka-probe", "note": "Excel 行 2"}
}
```

- `contractVersion="1"` 时，`source` 必须引用 PROGRAM 资产（`asset` 或 `assetId`）；
- `command.command` 必须包含该资产的入口脚本名（如 `bash run.sh`）；
- `workingDir` 只能是程序包内相对路径，不能以 `/` 开头或含 `..`；
- 程序运行所需的 broker 地址等**非密钥**参数可以放 `executor.env`；账号密码只能由执行节点宿主环境提供。

MANUAL：

```json
{
  "type": "MANUAL",
  "manual": {"instructions": "在控制台开启消息轨迹，发送并消费一条消息，截图生产者/Broker/消费者链路。"},
  "source": {"kind": "MANUAL"}
}
```

MANUAL 不允许自动断言；验收步骤写入 `steps` / `manual.instructions`，运行结果由人工判定。

### 7.3 断言

| source | 适用类型 | selector | 说明 |
|---|---|---|---|
| `HTTP_STATUS` | HTTP | 忽略 | 期望状态码字符串 |
| `HEADER` | HTTP | 响应头名 | 期望值 |
| `JSON_PATH` | HTTP | `$.a.b[0]` | 期望值 |
| `BODY` | HTTP | 忽略 | 期望值 |
| `EXIT_CODE` | COMMAND | 忽略 | 期望退出码 |
| `STDOUT` / `STDERR` | COMMAND | 忽略 | 期望包含/匹配内容 |
| `FILE_EXISTS` / `FILE_SHA256` | COMMAND | 相对路径 | 文件断言 |
| `CUSTOM` | COMMAND | 可空 | 程序 result.json 自带断言 |

`op`：`EQUALS` / `CONTAINS` / `NOT_CONTAINS` / `REGEX` / `EXISTS` / `NOT_EXISTS`。
`expected` 必须是字符串；数字请写成 `"200"`。程序型用例通常只需 `EXIT_CODE=0`，更细的断言由程序
`result.json` 输出，运行详情会合并展示。

### 7.4 来源

| 写法 | 解析 |
|---|---|
| `{"kind":"ASSET","asset":"kafka-probe"}` | 使用包内资产 key，导入时解析为服务端 assetId |
| `{"kind":"ASSET","assetId":12}` | 直接引用项目内已有资产；必须是已评审资产 |
| `{"kind":"MANUAL"}` / 省略 | 无资产来源 |
| `{"kind":"LEGACY"}` | 历史来源标记 |

`asset` 与 `assetId` 只能二选一。引用 PROGRAM 资产时 `command.contractVersion` 必须为 `"1"`；
引用任何资产时，资产必须已评审通过（`APPROVED`）。

## 8. 评审

- 默认不评审：导入的模块/套件/用例/资产保持 `DRAFT`（或已有状态）。
- 传入 `--review` 时，按 bundle 声明的 `review` 执行：
  - 资产：`APPROVED` / `REJECTED`；
  - 套件/用例：`APPROVED` / `DEPRECATED`。
- `DRAFT` 是「不主动评审」，不会把已评审实体降级。
- 评审顺序：资产 → 套件 → 用例；程序型用例引用的资产先通过评审。
- 已有用例在 `--on-existing update` 更新后会回到 `DRAFT`（服务端版本语义）；需要保持可执行时同时传 `--review`。

## 9. 幂等与冲突

| 实体 | 身份 | 已存在时行为 |
|---|---|---|
| 项目 | `id` 或 `name` | 复用；同名多个失败 |
| 模块 | 项目内 `name` | 复用 |
| 套件 | 项目内 `name` | 复用；模块不一致失败，类型不一致警告 |
| 资产 | `name + role` | SHA-256 一致复用；不一致失败 |
| 用例 | 项目内 `caseKey` | 默认跳过；`--on-existing update` 更新；套件不一致失败 |

重复执行同一个 bundle：

- 默认 `--on-existing skip`：不产生新实体，只补齐缺失项；如有 `--review`，会把仍未评审的实体评审到声明状态。
- `--on-existing update`：更新已存在用例（版本语义由服务端处理），适合迭代用例内容。

导入器不做事务回滚。中途失败时，已写入的实体保留，报告会列出已完成动作；修复后重新执行即可，
幂等规则保证不会重复创建。

## 10. 凭据与敏感信息

- 导入器登录凭据只来自 `DEVMIND_USERNAME` / `DEVMIND_PASSWORD` / `DEVMIND_TOKEN` 或命令行参数；
  不写入 bundle、报告或日志。建议用环境变量，避免出现在进程列表。
- bundle 不得包含明文密码、token、Cookie、SASL JAAS 配置。导入器会拒绝：
  - `executor.env` 中疑似密钥的键；
  - HTTP `params` / `headers` 中疑似凭据的键；
  - `project.remoteUrl` 中的用户名/密码。
- HTTP `body`、`command.command` 无法可靠静态识别，包作者必须确保其中没有明文凭据。
- 程序型用例的密钥由执行节点宿主环境提供（如 `KAFKA_USERNAME` / `KAFKA_PASSWORD`）；
  CAP-104 服务端生成 `input.json` 时会剔除敏感键，程序也不得把密钥写入 stdout/stderr、artifacts 或 `result.json`。
- 报告不记录请求/响应正文，只记录动作、ID、名称与错误摘要；URL 中的 userinfo 会被去除。

## 11. 命令行

```bash
# 只做离线规范校验（不连服务端）
python tools/test-import/import_cases.py bundle.json --validate-only

# 预览：读取服务端现状并输出计划，不写入
DEVMIND_PASSWORD=... python tools/test-import/import_cases.py bundle.json \
  --base http://127.0.0.1:8080 --dry-run

# 正式导入并执行声明的评审
DEVMIND_PASSWORD=... python tools/test-import/import_cases.py bundle.json \
  --base http://127.0.0.1:8080 --review

# 迭代更新用例内容并重新评审
DEVMIND_PASSWORD=... python tools/test-import/import_cases.py bundle.json \
  --on-existing update --review
```

| 参数 | 说明 |
|---|---|
| `--base` | Dev-Mind 地址；自动补 `/api`，默认 `http://127.0.0.1:8080` |
| `--username` / `--password` / `--token` | 登录凭据；环境变量优先 |
| `--insecure` | 跳过 HTTPS 证书校验（仅自签名环境） |
| `--review` | 执行 bundle 声明的评审 |
| `--on-existing skip\|update` | 已存在 `caseKey` 的处理方式，默认 `skip` |
| `--project-id` | 覆盖 bundle 的目标项目 |
| `--dry-run` | 只读预览，不写入 |
| `--validate-only` | 离线校验，不连服务端 |
| `--report` | 报告路径，默认 `tmp/test-import/import-<时间>.json` |
| `--timeout` | HTTP 超时秒数，默认 60 |

退出码：`0` 成功/预览/校验通过；`1` 服务端状态冲突或运行失败；`2` 导入包规范错误；`130` 中断。
报告包含 `status`、`actions`、`counts`、`warnings`、`error`，可直接用于审计或 CI 归档。

## 12. Kafka POC 验证

Kafka POC 的测试程序与导入包放在仓库外的工作区（例如 `D:/apusic/kafka-poc`），**不提交到本仓库**。
该工作区使用本规范生成 `bundle/kafka-poc-bundle.json`，资产为预构建的程序 ZIP，用例覆盖：

- 基础消息模型、同步/异步/批量发送；
- 送达语义、幂等生产、事务提交/回滚、分区内顺序；
- 消费组集群消费、再平衡、广播、Key/Header 过滤、重试、Offset 提交与回溯；
- 消息堆积、压缩、Topic/Group 管理、分区扩容、自定义分区器、消息幂等识别；
- DLQ、消息轨迹、ACL、配置兼容、SpringBoot/Python 客户端兼容等人工验收项。

Kafka 程序通过 `executor.env` 传入非密钥模式参数，通过执行节点宿主环境读取 broker 地址与 SASL 凭据；
所有依赖真实集群的模式在没有 broker 时返回 `blocked`，不会伪造通过。仓库内的验证使用程序自检模式，
只验证「导入 → 上传 → 评审 → 创建用例 → 节点执行 → 证据链」链路。

## 13. 已知限制

1. 不支持删除或迁移已有实体；冲突时失败并提示人工处理。
2. 不支持用例跨套件移动；`caseKey` 是项目级不可变身份。
3. 不支持更新模块/套件的已有元数据（名称/模块归属）；只做复用与一致性校验。
4. 资产同名内容变化会失败；通过 `name` 带版本号实现升级。
5. 导入是顺序执行，不保证整体原子性；失败后重跑依赖幂等规则收敛。
6. 不处理指标权重/评分；`metadata` 中的相关字段仅作追溯，不落库、不参与统计。
