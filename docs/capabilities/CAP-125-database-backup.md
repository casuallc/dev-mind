# CAP-125 PostgreSQL 数据备份与恢复

> 能力 ID：CAP-125 ｜ 分类：底座 ｜ 状态：已实现 ｜ 日期：2026-12-23
> 决策记录：备份方式定稿 **pg_dump 逻辑备份（-Fc 全量）**——单机、库百 MB 级，
> 全量分钟级完成，WAL 增量复杂度高本期不做；调度用**「小时 tick + DB 配置比对」**
> （抄 CAP-114：`@Scheduled(fixedDelay=1h, initialDelay=5min)`，策略落库单行表，
> 改即生效不重启，@Scheduled cron 表达式吃不了 DB 值）；连接信息**单一事实源** =
> 从 Spring Environment 读 `spring.datasource.*`，密码经子进程环境变量 `PGPASSWORD`
> 传入（禁上命令行/ps）；传输零新增 Java 依赖，ProcessBuilder 调系统 `cp`/`scp`/`ssh`
> （部署机 Linux，链路已在 deploy 脚本体系验证）；非 PG 数据源能力显式置「不可用」
> （页面与 status 接口明示，不静默跳过）。

## 1. 目的

dev-mind 的数据绝大部分在 PostgreSQL 中，且为单机部署，此前**没有任何数据库备份机制**
（部署换包只备份程序目录）。磁盘损坏、主机故障、误删误操作、升级失败
（`ddl-auto=update` 升级即改库、无快照）任一发生 → 数据全丢且不可恢复，是典型单点风险。

本能力建立可持续运行的备份与恢复机制：

- 平台内定时对 PG 做全量逻辑备份（`pg_dump -Fc`，含 schema 与数据）；
- 备份产物校验（大小 + SHA-256 + `pg_restore --list`）并传输到独立存储
  （SSH 远端目录 / 本机挂载的独立磁盘），与库机隔离；
- 本地与远端各自执行保留策略（日留存 + 月度归档）；
- 备份失败、超期未成功、传输失败经通知中心 P1 告警；
- 后台「系统设置」菜单 →「数据备份」页签提供配置、状态观测（最近备份时间/大小/耗时/历史）与手动触发；
- 恢复侧产出 runbook（不依赖平台存活）并演练实测 RTO。

验收基准（写死为验收依据）：**RPO ≤ 24h**（每日 1 次自动全量），**RTO ≤ 2h**
（建库 + pg_restore + 改配置重启，百 MB 级库分钟级可完成）。

## 2. 功能需求

### 备份核心能力（M1）

- **FR-01 备份策略配置**：新增 `GET/PUT /api/backups/config`，读写平台级单行配置
  `backup_config`（id 固定 1）：`enabled`（默认 true）、`runHour`（0~23，默认 3）、
  `retentionDays`（1~365，默认 14）、`archiveMonths`（0~60，默认 6；0=不做月度归档）、
  `pgDumpPath`（默认空=PATH 探测）、`verifyRestore`（临时库恢复深校验，默认 false）、
  `targetType`（NONE/LOCAL_DIR/SSH，默认 NONE）与目标参数。首次 GET 无配置行返回
  默认值不落库（PUT 才建行，同 CAP-114 FR-01）。
- **FR-02 定时备份调度**：`BackupScheduledTask` 每小时 tick（`fixedDelay=1h`，
  首跑延迟 5min），tick 内读 DB 配置：`enabled=true` 且当前小时 == runHour 且
  `lastSuccessAt` 不在今天 → 触发一轮。`@EnableScheduling` 放模块内独立配置类
  （照 AgentSchedulingConfig 先例）。非 PG 数据源调度跳过。
- **FR-03 超期巡检**：tick 同时比对 `lastSuccessAt`，距今超过 36h（24h 周期 × 1.5）
  仍未成功 → 发一次 `backup.overdue` 通知（entityId 固定串，通知中心去重窗口兜底，
  不刷屏）。
- **FR-04 备份执行器**：`BackupExecutionService` 进程内互斥（存在 RUNNING 记录即拒绝
  新触发，手动 409 / 定时跳过）；从 Environment 读 `spring.datasource.url/username/
  password` 解析 `jdbc:postgresql://host:port/db`；ProcessBuilder 调
  `pg_dump -Fc -f data/backups/devmind-<yyyyMMdd-HHmmss>.dump`（PGPASSWORD 走子进程
  环境变量，超时 30min，stderr 尾巴截取 2KB 进 errorMessage）；触发/执行方法
  **禁 @Transactional**（靠 save 自身事务即时提交）。
- **FR-05 备份有效性校验**：dump 成功后校验链 = 文件存在且 size>0 → 计算 SHA-256
  落库 → `pg_restore --list` 可读性校验；任一不过 → 状态 `VERIFY_FAILED`（告警照发）。
  `verifyRestore=true` 时追加临时库恢复深校验（建 `devmind_verify_<ts>` 临时库灌入
  后删除），默认关。
- **FR-06 保留策略**：每轮成功后清理——删除超 `retentionDays` 的 DAILY 记录与文件；
  每月首个 SUCCESS 备份标记 `MONTHLY_ARCHIVE`（文件名追加 `-monthly`），保留
  `archiveMonths` 个月、豁免日留存清理。
- **FR-07 失败告警**：dump 失败 / 校验失败 / 执行异常 → 通知中心
  `NotificationService.emit(NotificationDraft(P1, "backup.failed", …, "backup", 记录ID))`
  （ObjectProvider 探测注入，调用范式同 DeploymentService.notify）；成功不发通知。
- **FR-08 观测与手动触发 API**：`GET /api/backups/status`（enabled + 数据源是否 PG +
  最近成功时间/大小/耗时 + 下次预计执行 + 超期标记 + 进行中记录）；`GET /api/backups`
  分页记录倒序；`POST /api/backups/run` 手动立即备份（无视 enabled/runHour，异步执行
  立即返回记录，RUNNING 冲突 409）；`POST /api/backups/{id}/verify` 重跑
  `pg_restore --list`（演练抽验用）。
- **FR-09 系统设置「数据备份」页签**：后台「系统设置」→「数据备份」（`/admin/system-settings/db-backup`，
  初版在个人设置 `/settings/db-backup`，已迁入后台；旧路径重定向）：状态卡（非 PG 时整页置灰提示「当前数据源非 PostgreSQL」）+
  配置表单（开关/执行时间 Select 0~23/保留天数/归档月数/pg_dump 路径/传输目标）+
  分页记录表格（状态 Tag、sha256 短码 Tooltip、错误展开、传输状态列）+ Card extra
  （刷新/保存按权限门控/「立即备份」触发后轮询 status）。
- **FR-10 权限登记**：MenuCatalog 加 `tab("admin.system-settings","db-backup","数据备份",20)`
  与 `action("admin.system-settings","manage-db-backup","管理数据备份",10,true,seedFrom 旧数据备份授权)`
  （平台级配置，普通用户默认不可见不可改）；ApiPermissionCatalog 登记
  PUT config / POST run / POST verify / POST transfer 写规则。

### 异地落地（M2）

- **FR-11 LOCAL_DIR 目标**：`targetDir` 指向本机挂载的独立磁盘/NAS 路径，备份校验
  通过后 `cp` 到该目录，落盘后重算 sha256 与原值比对，不一致判传输失败。
- **FR-12 SSH 目标**：`sshHost/sshPort/sshUser` + `targetDir`（远端目录）；认证用
  部署机既有 SSH key（不引入账号密码配置）；`scp -P <port>` 上传 → `ssh` 远端执行
  `sha256sum` 复核 → 远端保留清理：**只删 `devmind-*.dump` 前缀**的文件，文件名含
  `-monthly` 的月度归档按 archiveMonths 豁免（防误删他人文件）。
- **FR-13 传输失败语义**：目标不可达/鉴权失败/校验不一致 → **不回滚备份本体**，
  `transferStatus=FAILED`、errorMessage 记录原因、发 `backup.transfer_failed` 通知；
  页面对 FAILED 记录提供「重试传输」（`POST /api/backups/{id}/transfer`）。
- **FR-14 目标联表校验**：PUT config 时 `targetType=LOCAL_DIR` 必填 targetDir；
  `targetType=SSH` 必填 sshHost/sshUser/targetDir（sshPort 默认 22）。

### 恢复手册与演练（M3）

- **FR-15 恢复 runbook**：`docs/guides/backup-restore-runbook.md` 覆盖——恢复到新实例
  （主机损毁）、覆盖恢复（误删/升级失败，旧库改名留存）、演练规程（临时库恢复 +
  抽表对行数 + 记录耗时）、运维纪律（发版升级前手动触发一次备份；pg_dump 客户端版本
  不得低于服务端；auth.key 不随库备份、必须另行保管）。
- **FR-16 真实演练**：测试环境按「覆盖恢复」路径用最近一次真实备份（含从异地存储
  取回环节）恢复到临时库，抽 3 张以上业务表核对行数，实测恢复耗时记入 runbook
  「演练记录」节（对照 RTO ≤ 2h）。

## 3. 否决方案

- **WAL 归档增量备份（PITR）**：单机百 MB 级库全量分钟级完成，增量 + 基线管理的
  运维复杂度与收益不匹配；后续库量级上来再单独立项。
- **动态 cron（SchedulingConfigurer 按 DB 值注册）**：同 CAP-114 否决理由——「小时
  tick + 配置比对」语义等价、实现三十行、改配置即生效。
- **JSch 等 Java SSH 库**：引入新依赖做系统 `ssh/scp` 已能做的事；部署机链路已在
  deploy 脚本体系验证，零依赖更稳。
- **接 devmind-execution StepRunner / CAP-80 异步任务框架**：备份是服务端进程内任务，
  无分步日志流需求；CAP-80 的 ShellTaskHandler 是把命令下发 runner 节点执行，拿不到
  服务端 datasource 凭据、产物落在远端节点，语义不符。
- **对象存储（S3/OSS）SDK**：本期以 SSH/挂载盘两类目标覆盖「独立存储」要求，对象存储
  后续单独立项。
- **静态加密（GPG 加密备份文件）**：密钥保管问题会抵消收益；本期靠 SSH 传输加密 +
  目标目录权限收敛，列为后续项。
- **放 /admin 菜单后台**：平台级策略配置 + 状态观测的既有范式是 /settings tab
  （CAP-114），/admin 路由引入菜单配置负担无收益。

## 4. 架构与模块归属

```
devmind-backup（新 Maven 模块；依赖 devmind-common + devmind-notification，同 session 写法）
  config/BackupSchedulingConfig      —— @EnableScheduling（独立配置类）
  entity/BackupConfigEntity          —— backup_config（单行，id 固定 1）
  entity/BackupRecordEntity          —— backup_record（执行记录）
  repository/BackupConfigRepository / BackupRecordRepository
  dto/BackupConfigView / BackupRecordView / BackupStatusView
  service/PgDumpRunner               —— ProcessBuilder 封装（pg_dump/pg_restore --list/临时库恢复）
  service/BackupConfigService        —— 配置读写 + 校验（默认值不落库）
  service/BackupExecutionService     —— 执行器：互斥 + dump/校验/归档/保留/传输状态机
  service/BackupTransferService      —— 传输目标：LOCAL_DIR / SSH（M2）
  service/BackupScheduledTask        —— 小时 tick：到点触发 + 超期巡检
  controller/BackupController        —— /api/backups/**

devmind-auth
  menu/MenuCatalog                   —— tab db-backup + action manage-db-backup（seed 自 admin 区）
  menu/ApiPermissionCatalog          —— PUT/POST 写规则

frontend
  features/backup/（api.ts / types.ts / components/BackupPanel.tsx，自包含）
  features/auth/pages/SettingsPage.tsx + components/SettingsViewSwitch.tsx —— 第 6 个 tab

根 pom.xml / devmind-app/pom.xml —— 模块登记
```

## 5. 数据模型

`ddl-auto=update` 自动演进，两张新表，无迁移脚本。红线遵守：列名避开 H2 保留字
（`run_hour` 不用 `hour`）；字符串默认值 `@ColumnDefault("'NONE'")` 带引号；长文本
（last_report/error_message）用 `@JdbcTypeCode(SqlTypes.LONGVARCHAR)`（禁裸 @Lob）。

### backup_config（单行，id 固定 1）

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT PK | 固定 1 |
| enabled | BOOLEAN 默认 true | 总开关 |
| run_hour | INT 默认 3 | 每日执行小时（0~23） |
| retention_days | INT 默认 14 | 日常备份保留天数 [1,365] |
| archive_months | INT 默认 6 | 月度归档保留月数 [0,60]，0=不归档 |
| pg_dump_path | VARCHAR | pg_dump/pg_restore 客户端路径，空=PATH 探测 |
| verify_restore | BOOLEAN 默认 false | 深校验开关（临时库恢复验证） |
| target_type | VARCHAR 默认 'NONE' | NONE / LOCAL_DIR / SSH |
| target_dir | VARCHAR | LOCAL_DIR 路径或 SSH 远端目录 |
| ssh_host / ssh_port / ssh_user | VARCHAR/INT/VARCHAR | SSH 目标（端口默认 22，key 认证） |
| last_run_at / last_success_at | TIMESTAMP | 调度比对与页面展示 |
| last_report | LONGVARCHAR | 上次执行报告（JSON 文本） |
| updated_at / updated_by | TIMESTAMP/VARCHAR | 配置最后修改 |

### backup_record

| 列 | 类型 | 说明 |
|---|---|---|
| id | BIGINT IDENTITY PK | 主键 |
| trigger_type | VARCHAR | SCHEDULED / MANUAL |
| backup_type | VARCHAR 默认 'DAILY' | DAILY / MONTHLY_ARCHIVE |
| status | VARCHAR | RUNNING / SUCCESS / FAILED / VERIFY_FAILED |
| file_name / file_path | VARCHAR | 产物名与本地路径 |
| size_bytes / sha256 | BIGINT/VARCHAR(64) | 大小与校验和 |
| transfer_status | VARCHAR 默认 'NONE' | NONE / PENDING / OK / FAILED |
| transfer_target | VARCHAR | 实际落地目标描述（如 user@host:dir） |
| verify_status | VARCHAR | OK / FAILED / SKIPPED |
| error_message | LONGVARCHAR | 失败原因（stderr 尾巴截断 2KB） |
| started_at / finished_at / duration_ms | TIMESTAMP/BIGINT | 耗时，供 RTO/趋势观察 |

## 6. API 概要

| 方法/路径 | 说明 | 权限 |
|---|---|---|
| `GET /api/backups/config` | 读配置（无行返回默认值不落库） | 登录 |
| `PUT /api/backups/config` | 写配置（范围校验 + target 联表必填） | `admin.system-settings.action.manage-db-backup` |
| `GET /api/backups/status` | 聚合状态（enabled/PG/最近成功/下次执行/超期/进行中） | 登录 |
| `GET /api/backups?page=&size=` | 分页记录倒序（PageView） | 登录 |
| `POST /api/backups/run` | 手动立即备份（异步；RUNNING 冲突 409） | 同写权限 |
| `POST /api/backups/{id}/verify` | 重跑 `pg_restore --list` 校验 | 同写权限 |
| `POST /api/backups/{id}/transfer` | 重试传输（M2，仅 transferStatus=FAILED 记录） | 同写权限 |

## 7. 安全

- 密码不出现在命令行/日志/ps：PGPASSWORD 仅经子进程环境变量传入；配置接口不回显
  datasource 密码（连接信息从 Environment 读，不入库）。
- 备份文件含全量敏感数据（集成凭证密文、用户数据）：传输走 SSH（链路加密）；目标
  目录权限收敛；本地暂存 `data/backups/` 随保留策略收敛，防撑盘。
- **auth.key 不随库备份**：集成凭证加密密钥在 `data/auth.key`，与恢复强相关——
  runbook 明确其必须另行保管（与 env-migration-runbook 口径一致），否则恢复后集成
  凭证全废。
- 远端清理**只删 `devmind-*.dump` 前缀**文件（月度归档 `-monthly` 豁免），防误删
  目标机上他人文件。
- 权限：配置/记录 GET 全认证可读；PUT/POST 走 `manage-db-backup` 写规则，tab/action
  默认授权 seed 自 admin 区（普通用户默认不可见）。
- 平台自身死亡时无法告警（调度与告警都在平台进程内）：接受该盲区并声明——告警覆盖
  「平台活着但备份链路坏了」这一最高频场景；恢复手册不依赖平台（纯 pg_restore +
  远端文件）；远端 watchdog 列为后续项。

## 8. 里程碑

- **M1 备份核心能力**（已交付）：FR-01~10——模块 + 配置/调度/dump/校验/保留/告警/
  API/后台系统设置页签。
- **M2 异地落地**（已交付）：FR-11~14——LOCAL_DIR/SSH 目标 + 远端校验与保留 +
  传输状态与重试。
- **M3 恢复手册与演练**（已交付）：FR-15~16——runbook 入库 + 测试环境实测 RTO
  记录（演练记录见 docs/guides/backup-restore-runbook.md 第 5 节）。

## 9. 验收标准

- `mvn -q test` 全绿（含 common 的 LobColumnTypeTest 回归；devmind-backup 单测覆盖：
  保留策略日留存边界/月度归档豁免/跨月跨年、调度判定 runHour/lastSuccessAt/超期 36h、
  配置校验、非 PG 禁用判定、PgDumpRunner mock 注入的 dump 失败/校验失败状态机分支、
  远端清理命令前缀约束、传输失败落库+通知、sha256 复核不一致判定）。
- `npx tsc -b` 通过。
- H2 环境：后台「系统设置」→「数据备份」页签出现，整页置灰并显示「当前数据源非 PostgreSQL」；
  status 接口返回 `postgresql=false`。
- PG 环境（docker postgres 或测试机）：`POST /api/backups/run` → 记录 SUCCESS、
  `data/backups/` 有 .dump、`pg_restore --list` 通过、页面可见；pg_dump_path 改错再
  触发 → 记录 FAILED 且通知中心收到 `backup.failed`。
- M2：LOCAL_DIR 目标 → 目标目录出现文件且 sha256 一致；SSH 目标 → 远端有文件、
  改坏远端文件重试传输可发现不一致；ssh_host 改错 → transferStatus=FAILED 且收到
  `backup.transfer_failed`；远端清理只删 `devmind-*.dump` 前缀。
- M3：runbook 步骤可复现；演练记录节有真实数据且恢复结果正确，实测 RTO 对照 ≤ 2h。

## 10. 风险与开放问题

| # | 项 | 口径 |
|---|---|---|
| R1 | 平台自身死亡时「超期未备份」告警发不出（调度与告警同进程） | 接受并声明（见安全节）；远端 watchdog/独立 cron 脚本为后续项 |
| R2 | 开发机默认 H2，pg_dump 链路无法本机验证 | 非 PG 显式置「不可用」；PG 链路 E2E 在 docker/测试环境执行 |
| R3 | pg_dump 客户端版本低于 PG 服务端 → 备份失败 | pgDumpPath 可指定；错误原文进 errorMessage 并告警；runbook 写明版本要求 |
| R4 | ddl-auto=update 升级改库无快照，升级失败时最近备份可能隔近 24h | runbook 运维纪律：发版升级前手动触发一次备份（页面「立即备份」） |
| R5 | 备份文件含全量敏感数据 | SSH 传输加密 + 目标目录权限收敛；静态加密列后续项 |
| R6 | 本地暂存盘写满 | 保留策略收敛本地份数（日留存 + 月度归档） |
| R7 | 定时与手动触发撞车 / 上一轮没跑完 | 进程内互斥（RUNNING 记录存在即拒绝；单机部署语义足够） |
| O1 | 对象存储（S3/OSS）目标 | 展望，单独立项 |
| O2 | 备份文件静态加密（GPG） | 展望 |
| O3 | 增量备份 / PITR | 展望，库量级上来再评估 |
