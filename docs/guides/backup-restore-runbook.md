# 备份恢复 Runbook（CAP-125 数据备份）

> 适用：dev-mind 平台 PostgreSQL 数据库的灾难恢复与恢复演练。
> 备份侧由平台「系统设置 → 数据备份」承担（pg_dump 全量自定义格式 `.dump`，
> 每日定时 + 保留策略 + LOCAL_DIR/SSH 异地传输）；本手册只管**恢复**，不依赖平台存活。

## 1. 运维纪律（先读）

1. **发版/升级/高危数据操作前，必须手动触发一次备份**：后台「系统设置 → 数据备份」页签「立即备份」，确认记录
   `SUCCESS` 且校验通过后再动手。
2. **pg_dump 客户端版本必须 ≥ 服务端版本**（低版本客户端导高版本库会报错或静默丢新特性）。
   恢复侧同理：pg_restore 用与备份相同或更高的版本。跨大版本升级后记得同步升级部署机的
   postgresql-client。
3. **`data/auth.key` 不在备份里**（pg_dump 只导数据库，不导文件系统）。它用于解密集成
   凭证（GitLab/Jira/GitHub PAT 等），丢失等于所有集成凭证作废。必须**另行离线保管**，
   迁移/换机时单独搬运（见 env-migration-runbook.md）。
4. **目标指标：RPO ≤ 24h，RTO ≤ 2h**。每日一次全量保证 RPO；实测百 MB 级库恢复为秒级，
   RTO 余量很大。超过 36h 无成功备份平台会发 `backup.overdue` P1 通知，收到须当日处理。
5. 备份产物含全部业务数据，目标目录权限须收敛（建议 700 / 仅部署账号可读）；
   SSH 传输走既有部署密钥，不新增密码凭证。

## 2. 恢复前通用检查

```bash
# 确认产物完整：大小 > 0、SHA-256 与备份记录一致（页面文件名列 Tooltip 可查）
sha256sum devmind-<yyyyMMdd-HHmmss>.dump
# 结构可读性（不用连库）
pg_restore --list devmind-<yyyyMMdd-HHmmss>.dump | head -20
```

恢复目标库的属主建议与平台连接账号一致，避免权限补齐环节：

```bash
sudo -u postgres createdb -O <平台库账号> <目标库>
# pg_restore 关属主/权限回放，角色差异不会炸
sudo -u postgres pg_restore -d <目标库> --no-owner --no-privileges <dump文件>
```

## 3. 场景 A：恢复到新实例（主机损毁 / 换机）

前提：备份产物在异地（挂载盘或 SSH 远端）有一份；auth.key 离线保管可用。

1. 新机装 PG（大版本 ≥ 原服务端）与 postgresql-client。
2. 建库账号与空库，密码可重新设置（平台侧配置同步改）：
   ```bash
   sudo -u postgres psql -c "CREATE ROLE devmind LOGIN PASSWORD '<新密码>'"
   sudo -u postgres createdb -O devmind devmind
   ```
3. 从异地取回最近一份 SUCCESS 备份并复核 sha256（与备份记录一致）：
   ```bash
   scp -P <port> <user>@<备份机>:<目录>/devmind-<ts>.dump /tmp/
   sha256sum /tmp/devmind-<ts>.dump
   ```
4. 灌入：`sudo -u postgres pg_restore -d devmind --no-owner --no-privileges /tmp/devmind-<ts>.dump`
5. 按新机重写 `application-local.yml`（库连接等）→ 部署程序包（deploy 脚本）→ 启动。
6. 搬回 `data/auth.key`；逐个集成「测试连接」验证解密链。
7. 验证清单：`/api/health` UP、登录正常、项目/需求/记录数据完整、起一个会话冒烟。

## 4. 场景 B：覆盖恢复（误删数据 / 升级失败回滚）

思路：**旧库改名留存（不直接 drop），同名新库灌备份**，确认无误后再清理旧库。

```bash
# 0) 先停平台应用（有连接时 ALTER DATABASE ... RENAME 会被拒）
systemctl stop devmind   # 或停掉对应 java 进程

# 1) 旧库改名留存；建同名新库
sudo -u postgres psql -c "ALTER DATABASE devmind RENAME TO devmind_bad_$(date +%Y%m%d_%H%M%S)"
sudo -u postgres createdb -O devmind devmind

# 2) 灌入最近一份成功备份（本地或先从异地取回，见场景 A 第 3 步）
sudo -u postgres pg_restore -d devmind --no-owner --no-privileges devmind-<ts>.dump

# 3) 起平台验证；确认业务正常后，观察数日再 DROP devmind_bad_* 释放空间
systemctl start devmind
```

注意：改名操作要求**零连接**（`database is being accessed by other users` = 应用没停干净）；
库名标识符不能带 `-`，时间戳用下划线。

## 5. 恢复演练规程（每季度至少一次，发版大改前必做）

不碰生产库，全程在临时库 `devmind_drill_<ts>` 进行：

1. **从异地存储取回**最近一份真实备份（含 SSH/挂载盘取回环节，验证异地副本可用），
   sha256 与备份记录比对一致。
2. 建临时库 → `pg_restore` 灌入 → **抽 ≥3 张业务表对行数**（与源库 `SELECT count(*)`
   逐表一致），并确认表总数一致。
3. **记录各阶段耗时**（取回 / 恢复 / 合计）到本文件「演练记录」节，对照 RTO ≤ 2h。
4. 演练结束 DROP 临时库。

```bash
TS=$(date +%Y%m%d_%H%M%S)
sudo -u postgres createdb -O devmind devmind_drill_$TS
sudo -u postgres pg_restore -d devmind_drill_$TS --no-owner --no-privileges devmind-<ts>.dump
for t in projects requirements work_items; do
  echo "== $t =="
  sudo -u postgres psql -tAc "SELECT count(*) FROM $t" devmind            # 源库基准
  sudo -u postgres psql -tAc "SELECT count(*) FROM $t" devmind_drill_$TS  # 恢复结果
done
sudo -u postgres psql -c "DROP DATABASE devmind_drill_$TS"
```

### 演练记录

| 日期 | 环境 | 备份产物 | 规模 | 取回+sha256 | 恢复耗时 | 全程 | 抽表行数 | 结果 |
|---|---|---|---|---|---|---|---|---|
| 2026-12-23 | 8.135.37.194 隔离 PG 15.18（E2E 实例，WI-3 实测） | `devmind-20261223-140222.dump`（SSH 目标取回） | 151 表 / 336 KiB | 一致（`75f9cb50…ffc5191a`） | 覆盖恢复 1.90s；临时库 1.97s | 5.26s | projects / requirements / work_items / users 四表源库与恢复库逐一一致 | PASS（RTO ≤ 2h 达标） |

演练脚本走查中确认的两个实操坑已写进上文：覆盖恢复前必须停应用（零连接才能改名）；
库名时间戳用 `_` 不用 `-`。

## 6. 失败排查速查

| 现象 | 处置 |
|---|---|
| 备份记录 FAILED，errorMessage 含 pg_dump 报错尾巴 | 先看是否版本不匹配/连接被拒/磁盘满；修好后「立即备份」重试 |
| 传输 FAILED | 检查目标目录存在与权限、SSH 免密链路；修好后记录行「重传」即可，不必重新备份 |
| `pg_restore` 报角色不存在 | 加 `--no-owner --no-privileges`（本手册所有命令已带） |
| 恢复后集成全部「测试连接」失败 | `data/auth.key` 没搬或不是原文件；从离线保管取回重启 |
