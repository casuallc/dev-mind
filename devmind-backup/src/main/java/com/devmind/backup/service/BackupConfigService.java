package com.devmind.backup.service;

import com.devmind.backup.dto.BackupConfigView;
import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.repository.BackupConfigRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Set;

/**
 * CAP-125 FR-01/FR-14：备份策略配置读写（无行返回默认值不落库，PUT 才建行）+ 数据源判定。
 *
 * <p>连接信息单一事实源 = Spring Environment 的 spring.datasource.*，不另配一份库连接；
 * 非 PostgreSQL 数据源时能力显式置「不可用」（status 接口与页面明示，调度跳过）。</p>
 */
@Service
public class BackupConfigService {

    // ---- 默认值（无配置行时的返回口径） ----
    static final boolean DEFAULT_ENABLED = true;
    public static final int DEFAULT_RUN_HOUR = 3;
    static final int DEFAULT_RETENTION_DAYS = 14;
    static final int DEFAULT_ARCHIVE_MONTHS = 6;
    static final int DEFAULT_SSH_PORT = 22;
    static final int MIN_RETENTION_DAYS = 1;
    static final int MAX_RETENTION_DAYS = 365;
    static final int MAX_ARCHIVE_MONTHS = 60;

    private static final Set<String> TARGET_TYPES = Set.of(
            BackupConfigEntity.TARGET_NONE, BackupConfigEntity.TARGET_LOCAL_DIR, BackupConfigEntity.TARGET_SSH);

    private final BackupConfigRepository configRepo;
    private final Environment environment;

    public BackupConfigService(BackupConfigRepository configRepo, Environment environment) {
        this.configRepo = configRepo;
        this.environment = environment;
    }

    /** 读配置（无行返回默认值，不落库）。 */
    public BackupConfigView getConfig() {
        return toView(configRepo.findById(BackupConfigEntity.SINGLETON_ID).orElse(null));
    }

    /** 写配置（upsert 单行）；范围/联表校验失败 400。 */
    public BackupConfigView saveConfig(BackupConfigView req) {
        int runHour = req.runHour() != null ? req.runHour() : DEFAULT_RUN_HOUR;
        int retentionDays = req.retentionDays() != null ? req.retentionDays() : DEFAULT_RETENTION_DAYS;
        int archiveMonths = req.archiveMonths() != null ? req.archiveMonths() : DEFAULT_ARCHIVE_MONTHS;
        String targetType = req.targetType() == null || req.targetType().isBlank()
                ? BackupConfigEntity.TARGET_NONE : req.targetType().trim();
        if (runHour < 0 || runHour > 23) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "执行时间需在 0~23 点之间");
        }
        if (retentionDays < MIN_RETENTION_DAYS || retentionDays > MAX_RETENTION_DAYS) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "保留天数需在 " + MIN_RETENTION_DAYS + "~" + MAX_RETENTION_DAYS + " 天之间");
        }
        if (archiveMonths < 0 || archiveMonths > MAX_ARCHIVE_MONTHS) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "月度归档保留月数需在 0~" + MAX_ARCHIVE_MONTHS + " 之间（0=不做月度归档）");
        }
        if (!TARGET_TYPES.contains(targetType)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "目标类型仅支持 NONE（仅本地）/ LOCAL_DIR（挂载盘）/ SSH");
        }
        String targetDir = trim(req.targetDir());
        String sshHost = trim(req.sshHost());
        String sshUser = trim(req.sshUser());
        int sshPort = req.sshPort() != null ? req.sshPort() : DEFAULT_SSH_PORT;
        // FR-14：目标联表必填校验
        if (BackupConfigEntity.TARGET_LOCAL_DIR.equals(targetType) && targetDir == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "目标类型为挂载盘时，目标目录必填");
        }
        if (BackupConfigEntity.TARGET_SSH.equals(targetType)) {
            if (sshHost == null || sshUser == null || targetDir == null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "目标类型为 SSH 时，主机、用户、远端目录均必填");
            }
            if (sshPort < 1 || sshPort > 65535) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "SSH 端口需在 1~65535 之间");
            }
            // FR-14：SSH 目标参数要拼进 ssh/scp 远端命令，拒引号/空白/元字符（防注入）
            if (BackupTransferService.hasShellUnsafe(sshHost) || BackupTransferService.hasShellUnsafe(sshUser)
                    || BackupTransferService.hasShellUnsafe(targetDir)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "SSH 主机/用户/远端目录不允许包含引号、空白或 shell 元字符");
            }
        }

        BackupConfigEntity e = configRepo.findById(BackupConfigEntity.SINGLETON_ID)
                .orElseGet(BackupConfigEntity::new);
        e.setEnabled(req.enabled() == null || req.enabled());
        e.setRunHour(runHour);
        e.setRetentionDays(retentionDays);
        e.setArchiveMonths(archiveMonths);
        e.setPgDumpPath(trim(req.pgDumpPath()));
        e.setVerifyRestore(Boolean.TRUE.equals(req.verifyRestore()));
        e.setTargetType(targetType);
        e.setTargetDir(targetDir);
        e.setSshHost(sshHost);
        e.setSshPort(sshPort);
        e.setSshUser(sshUser);
        e.setUpdatedAt(Instant.now());
        return toView(configRepo.save(e));
    }

    /** 生效配置实体（执行器/调度用；无行返回 null，调用方按默认值兜底）。 */
    public BackupConfigEntity entity() {
        return configRepo.findById(BackupConfigEntity.SINGLETON_ID).orElse(null);
    }

    /** 生效配置实体，无行时返回内存默认值对象（不落库）。 */
    public BackupConfigEntity entityOrDefault() {
        BackupConfigEntity e = entity();
        if (e != null) {
            return e;
        }
        BackupConfigEntity d = new BackupConfigEntity();
        d.setEnabled(DEFAULT_ENABLED);
        d.setRunHour(DEFAULT_RUN_HOUR);
        d.setRetentionDays(DEFAULT_RETENTION_DAYS);
        d.setArchiveMonths(DEFAULT_ARCHIVE_MONTHS);
        d.setVerifyRestore(false);
        d.setTargetType(BackupConfigEntity.TARGET_NONE);
        d.setSshPort(DEFAULT_SSH_PORT);
        return d;
    }

    /**
     * 当前数据源是否 PostgreSQL；非 PG 返回 null（能力不可用：调度跳过、status 明示）。
     */
    public PgDumpRunner.PgDatasource postgresDatasource() {
        return PgDumpRunner.PgDatasource.parse(
                environment.getProperty("spring.datasource.url"),
                environment.getProperty("spring.datasource.username"),
                environment.getProperty("spring.datasource.password"));
    }

    /** 本地暂存目录（默认平台工作目录下 data/backups，可用 devmind.backup.dir 覆盖；随保留策略收敛）。 */
    public java.nio.file.Path backupDir() {
        return java.nio.file.Path.of(environment.getProperty("devmind.backup.dir", "data/backups"));
    }

    static BackupConfigView toView(BackupConfigEntity e) {
        if (e == null) {
            return new BackupConfigView(DEFAULT_ENABLED, DEFAULT_RUN_HOUR, DEFAULT_RETENTION_DAYS,
                    DEFAULT_ARCHIVE_MONTHS, null, false, BackupConfigEntity.TARGET_NONE,
                    null, null, DEFAULT_SSH_PORT, null, null, null, null);
        }
        return new BackupConfigView(
                e.getEnabled() == null || e.getEnabled(),
                e.getRunHour() != null ? e.getRunHour() : DEFAULT_RUN_HOUR,
                e.getRetentionDays() != null ? e.getRetentionDays() : DEFAULT_RETENTION_DAYS,
                e.getArchiveMonths() != null ? e.getArchiveMonths() : DEFAULT_ARCHIVE_MONTHS,
                e.getPgDumpPath(),
                Boolean.TRUE.equals(e.getVerifyRestore()),
                e.getTargetType() != null ? e.getTargetType() : BackupConfigEntity.TARGET_NONE,
                e.getTargetDir(), e.getSshHost(),
                e.getSshPort() != null ? e.getSshPort() : DEFAULT_SSH_PORT,
                e.getSshUser(),
                e.getLastRunAt(), e.getLastSuccessAt(), e.getLastReport());
    }

    private static String trim(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
