package com.devmind.backup.service;

import com.devmind.backup.dto.BackupRecordView;
import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import com.devmind.backup.repository.BackupConfigRepository;
import com.devmind.backup.repository.BackupRecordRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.notification.dto.NotificationDraft;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.service.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CAP-125 FR-04~07：备份执行器——进程内互斥 + dump/校验/归档/保留/传输状态机。
 *
 * <p>红线：触发与执行方法<strong>禁 @Transactional</strong>（靠 save 自身事务即时提交，
 * 否则异步线程看不到未提交行）。</p>
 *
 * <p>互斥双保险：DB 层存在 RUNNING 记录即拒绝新触发；RUNNING 超 40 分钟视为进程中断
 * （单机部署无第二执行者），补标 FAILED 放行。失败任一段发 backup.failed（P1），
 * 成功不发通知。</p>
 */
@Service
public class BackupExecutionService {

    private static final Logger log = LoggerFactory.getLogger(BackupExecutionService.class);

    static final Duration DUMP_TIMEOUT = Duration.ofMinutes(30);
    static final Duration LIST_TIMEOUT = Duration.ofMinutes(5);
    static final Duration DEEP_VERIFY_TIMEOUT = Duration.ofMinutes(15);
    /** RUNNING 记录超过该时长视为进程中断（dump 超时 30min + 余量），补标 FAILED 放行 */
    static final Duration STALE_RUNNING_AFTER = Duration.ofMinutes(40);

    private final BackupConfigRepository configRepo;
    private final BackupRecordRepository recordRepo;
    private final BackupConfigService configService;
    private final PgDumpRunner pgDumpRunner;
    private final BackupTransferService transferService;
    private final ObjectProvider<NotificationService> notificationService;
    private final ObjectMapper mapper;

    /** 手动触发与定时 tick 共用的单线程执行器（dump 长任务不能跑在调度线程上） */
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "db-backup");
        t.setDaemon(true);
        return t;
    });

    public BackupExecutionService(BackupConfigRepository configRepo,
                                  BackupRecordRepository recordRepo,
                                  BackupConfigService configService,
                                  PgDumpRunner pgDumpRunner,
                                  BackupTransferService transferService,
                                  ObjectProvider<NotificationService> notificationService,
                                  ObjectMapper mapper) {
        this.configRepo = configRepo;
        this.recordRepo = recordRepo;
        this.configService = configService;
        this.pgDumpRunner = pgDumpRunner;
        this.transferService = transferService;
        this.notificationService = notificationService;
        this.mapper = mapper;
    }

    /** 手动触发（POST /run）：无视 enabled/runHour；非 PG 400；RUNNING 冲突 409；异步执行立即返回记录。 */
    public BackupRecordView triggerManual() {
        if (configService.postgresDatasource() == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "当前数据源非 PostgreSQL，备份能力不可用");
        }
        return trigger(BackupRecordEntity.TRIGGER_MANUAL, true);
    }

    /** 定时触发（tick 到点）：非 PG / 已在跑 → 静默跳过（返回 false）。 */
    public boolean triggerScheduled() {
        if (configService.postgresDatasource() == null) {
            return false;
        }
        try {
            trigger(BackupRecordEntity.TRIGGER_SCHEDULED, false);
            return true;
        } catch (DevMindException e) {
            log.info("定时备份未触发: {}", e.getMessage());
            return false;
        }
    }

    private BackupRecordView trigger(String triggerType, boolean rejectConflict) {
        cleanStaleRunning();
        if (recordRepo.existsByStatus(BackupRecordEntity.STATUS_RUNNING)) {
            if (rejectConflict) {
                throw new DevMindException(ErrorCode.CONFLICT, "已有备份正在执行中，请稍后再试");
            }
            throw new DevMindException(ErrorCode.CONFLICT, "已有备份正在执行中");
        }
        BackupRecordEntity record = new BackupRecordEntity();
        record.setTriggerType(triggerType);
        record.setBackupType(BackupRecordEntity.TYPE_DAILY);
        record.setStatus(BackupRecordEntity.STATUS_RUNNING);
        record.setTransferStatus(BackupRecordEntity.TRANSFER_NONE);
        record.setStartedAt(Instant.now());
        record = recordRepo.save(record);

        BackupConfigEntity config = configService.entityOrDefault();
        config.setLastRunAt(Instant.now());
        configRepo.save(config);

        final long recordId = record.getId();
        executor.submit(() -> {
            try {
                execute(recordId);
            } catch (Exception e) {
                log.error("备份执行线程未捕获异常: record={}", recordId, e);
            }
        });
        return BackupRecordView.of(record);
    }

    /**
     * 备份执行本体（包可见便于单测同步驱动）：
     * dump → 校验（大小/sha256/pg_restore --list[/深校验]）→ 月度归档标记 → 传输 → 保留清理 → 落 SUCCESS。
     */
    void execute(long recordId) {
        BackupRecordEntity record = recordRepo.findById(recordId).orElse(null);
        if (record == null) {
            return;
        }
        BackupConfigEntity config = configService.entityOrDefault();
        PgDumpRunner.PgDatasource ds = configService.postgresDatasource();
        if (ds == null) {
            finish(record, BackupRecordEntity.STATUS_FAILED, "当前数据源非 PostgreSQL，备份能力不可用");
            notifyFailed(record);
            return;
        }
        String pgDumpPath = config.getPgDumpPath();
        try {
            Path dir = configService.backupDir();
            Files.createDirectories(dir);
            String fileName = BackupRetentionPolicy.newFileName(record.getStartedAt());
            Path output = dir.resolve(fileName);
            record.setFileName(fileName);
            record.setFilePath(output.toAbsolutePath().toString());
            recordRepo.save(record);

            // ---- dump ----
            PgDumpRunner.ExecResult dump = pgDumpRunner.pgDump(pgDumpPath, ds, output, DUMP_TIMEOUT);
            if (!dump.ok()) {
                deleteQuietly(output);
                finish(record, BackupRecordEntity.STATUS_FAILED, "pg_dump 执行失败" + dump.failureReason());
                notifyFailed(record);
                persistReport(record, config);
                return;
            }

            // ---- 校验：存在且 size>0 + SHA-256 + pg_restore --list ----
            String verifyError = verifyLocalFile(pgDumpPath, output, record);
            if (verifyError == null && Boolean.TRUE.equals(config.getVerifyRestore())) {
                verifyError = deepVerify(pgDumpPath, ds, output);
            }
            if (verifyError != null) {
                record.setVerifyStatus(BackupRecordEntity.VERIFY_FAILED);
                finish(record, BackupRecordEntity.STATUS_VERIFY_FAILED, verifyError);
                notifyFailed(record);
                persistReport(record, config);
                return;
            }
            record.setVerifyStatus(BackupRecordEntity.VERIFY_OK);

            // ---- 落 SUCCESS（归档标记/传输/保留都在成功之后） ----
            record.setStatus(BackupRecordEntity.STATUS_SUCCESS);
            record.setFinishedAt(Instant.now());
            record.setDurationMs(Duration.between(record.getStartedAt(), record.getFinishedAt()).toMillis());
            recordRepo.save(record);

            markMonthlyArchive(record, output, config);
            transferService.transfer(record, config);
            applyRetention(config);
            recordRepo.save(record);

            config.setLastSuccessAt(Instant.now());
            configRepo.save(config);
            persistReport(record, config);
            log.info("数据库备份完成: record={} file={} size={}B transfer={}",
                    record.getId(), record.getFileName(), record.getSizeBytes(), record.getTransferStatus());
        } catch (Exception e) {
            log.warn("数据库备份异常: record={} err={}", record.getId(), e.getMessage());
            finish(record, BackupRecordEntity.STATUS_FAILED, "备份执行异常: " + e.getMessage());
            notifyFailed(record);
            persistReport(record, config);
        }
    }

    /** 本地校验链：文件存在且 size>0 → 算 SHA-256 落库 → pg_restore --list。返回 null=通过。 */
    private String verifyLocalFile(String pgDumpPath, Path output, BackupRecordEntity record) {
        try {
            if (!Files.exists(output) || Files.size(output) <= 0) {
                return "备份产物不存在或为空文件: " + output;
            }
            record.setSizeBytes(Files.size(output));
            record.setSha256(sha256(output));
            recordRepo.save(record);
        } catch (IOException e) {
            return "备份产物读取失败: " + e.getMessage();
        }
        PgDumpRunner.ExecResult list = pgDumpRunner.pgRestoreList(pgDumpPath, output, LIST_TIMEOUT);
        if (!list.ok()) {
            return "pg_restore --list 校验失败" + list.failureReason();
        }
        return null;
    }

    /** 深校验（verifyRestore=true）：建临时库实际灌入后删除。返回 null=通过。 */
    private String deepVerify(String pgDumpPath, PgDumpRunner.PgDatasource ds, Path output) {
        String tempDb = "devmind_verify_" + System.currentTimeMillis();
        try {
            PgDumpRunner.ExecResult create = pgDumpRunner.createDatabase(pgDumpPath, ds, tempDb, DEEP_VERIFY_TIMEOUT);
            if (!create.ok()) {
                return "深校验建临时库失败" + create.failureReason();
            }
            PgDumpRunner.ExecResult restore = pgDumpRunner.restoreInto(pgDumpPath, ds, tempDb, output, DEEP_VERIFY_TIMEOUT);
            if (!restore.ok()) {
                return "深校验临时库恢复失败" + restore.failureReason();
            }
            return null;
        } finally {
            pgDumpRunner.dropDatabase(pgDumpPath, ds, tempDb, DEEP_VERIFY_TIMEOUT);
        }
    }

    /**
     * 月度归档：archiveMonths>0 且本月尚无归档 → 文件名追加 -monthly、backupType=MONTHLY_ARCHIVE
     * （豁免日留存清理；远端清理按 -monthly 豁免）。
     */
    private void markMonthlyArchive(BackupRecordEntity record, Path output, BackupConfigEntity config) throws IOException {
        int archiveMonths = config.getArchiveMonths() != null ? config.getArchiveMonths()
                : BackupConfigService.DEFAULT_ARCHIVE_MONTHS;
        if (archiveMonths <= 0 || record.getFinishedAt() == null) {
            return;
        }
        YearMonth month = YearMonth.from(record.getFinishedAt().atZone(ZoneId.systemDefault()));
        boolean hasArchiveThisMonth = recordRepo
                .findByStatusOrderByFinishedAtDesc(BackupRecordEntity.STATUS_SUCCESS).stream()
                .filter(r -> BackupRecordEntity.TYPE_MONTHLY_ARCHIVE.equals(r.getBackupType()))
                .filter(r -> r.getFinishedAt() != null)
                .anyMatch(r -> YearMonth.from(r.getFinishedAt().atZone(ZoneId.systemDefault())).equals(month));
        if (hasArchiveThisMonth) {
            return;
        }
        String archiveName = BackupRetentionPolicy.toArchiveName(record.getFileName());
        Path archivePath = output.resolveSibling(archiveName);
        Files.move(output, archivePath, StandardCopyOption.REPLACE_EXISTING);
        record.setBackupType(BackupRecordEntity.TYPE_MONTHLY_ARCHIVE);
        record.setFileName(archiveName);
        record.setFilePath(archivePath.toAbsolutePath().toString());
        recordRepo.save(record);
    }

    /**
     * 本地保留：删除超 retentionDays 的 DAILY、超 archiveMonths 的 MONTHLY_ARCHIVE
     * 记录与文件（只动 SUCCESS 终态记录）。
     */
    void applyRetention(BackupConfigEntity config) {
        int retentionDays = config.getRetentionDays() != null ? config.getRetentionDays()
                : BackupConfigService.DEFAULT_RETENTION_DAYS;
        int archiveMonths = config.getArchiveMonths() != null ? config.getArchiveMonths()
                : BackupConfigService.DEFAULT_ARCHIVE_MONTHS;
        Instant now = Instant.now();
        java.time.LocalDateTime nowLocal = java.time.LocalDateTime.ofInstant(now, ZoneId.systemDefault());
        for (BackupRecordEntity r : recordRepo.findByStatusOrderByFinishedAtDesc(BackupRecordEntity.STATUS_SUCCESS)) {
            if (r.getFinishedAt() == null) {
                continue;
            }
            java.time.LocalDateTime finishedLocal = java.time.LocalDateTime.ofInstant(r.getFinishedAt(), ZoneId.systemDefault());
            boolean expired = BackupRecordEntity.TYPE_MONTHLY_ARCHIVE.equals(r.getBackupType())
                    ? BackupRetentionPolicy.isArchiveExpired(finishedLocal, nowLocal, archiveMonths)
                    : BackupRetentionPolicy.isDailyExpired(finishedLocal, nowLocal, retentionDays);
            if (!expired) {
                continue;
            }
            if (r.getFilePath() != null) {
                deleteQuietly(Path.of(r.getFilePath()));
            }
            recordRepo.delete(r);
            log.info("保留策略清理备份: record={} file={} type={}", r.getId(), r.getFileName(), r.getBackupType());
        }
    }

    /**
     * POST /{id}/transfer：传输失败重试（CAP-125 FR-13）。仅 SUCCESS 且传输未成功的记录可重传；
     * 走与备份共用的单线程执行器异步执行（scp 大文件不堵 REST 线程），立即返回 PENDING 记录。
     */
    public BackupRecordView retryTransfer(long recordId) {
        BackupRecordEntity record = recordRepo.findById(recordId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "备份记录不存在: " + recordId));
        if (!BackupRecordEntity.STATUS_SUCCESS.equals(record.getStatus())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "仅备份成功的记录可重传");
        }
        if (BackupRecordEntity.TRANSFER_OK.equals(record.getTransferStatus())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "该记录已成功传输，无需重传");
        }
        BackupConfigEntity config = configService.entityOrDefault();
        String targetType = config.getTargetType() == null ? BackupConfigEntity.TARGET_NONE : config.getTargetType();
        if (BackupConfigEntity.TARGET_NONE.equals(targetType)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "未配置传输目标（NONE），无需重传");
        }
        if (record.getFilePath() == null || !Files.exists(Path.of(record.getFilePath()))) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "本地备份产物已不存在，无法重传（可能已被保留策略清理）");
        }
        record.setTransferStatus(BackupRecordEntity.TRANSFER_PENDING);
        recordRepo.save(record);
        executor.submit(() -> {
            try {
                transferService.transfer(recordRepo.findById(recordId).orElse(record), config);
            } catch (Exception e) {
                log.error("备份重传线程未捕获异常: record={}", recordId, e);
            }
        });
        return BackupRecordView.of(record);
    }

    /** POST /{id}/verify：对已有记录重跑 pg_restore --list（演练抽验用），同步返回结果。 */
    public BackupRecordView verify(long recordId) {
        BackupRecordEntity record = recordRepo.findById(recordId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "备份记录不存在: " + recordId));
        if (record.getFilePath() == null || !Files.exists(Path.of(record.getFilePath()))) {
            record.setVerifyStatus(BackupRecordEntity.VERIFY_FAILED);
            record.setErrorMessage("备份产物文件不存在: " + record.getFilePath());
            return BackupRecordView.of(recordRepo.save(record));
        }
        String pgDumpPath = configService.entityOrDefault().getPgDumpPath();
        PgDumpRunner.ExecResult list = pgDumpRunner.pgRestoreList(pgDumpPath, Path.of(record.getFilePath()), LIST_TIMEOUT);
        record.setVerifyStatus(list.ok() ? BackupRecordEntity.VERIFY_OK : BackupRecordEntity.VERIFY_FAILED);
        if (!list.ok()) {
            record.setErrorMessage("pg_restore --list 校验失败" + list.failureReason());
        }
        return BackupRecordView.of(recordRepo.save(record));
    }

    /** 进程中断的 RUNNING 残骸（单机无第二执行者，超 40min 必是崩溃残留）：补标 FAILED 放行。 */
    private void cleanStaleRunning() {
        Instant cutoff = Instant.now().minus(STALE_RUNNING_AFTER);
        for (BackupRecordEntity r : recordRepo.findByStatus(BackupRecordEntity.STATUS_RUNNING)) {
            if (r.getStartedAt() != null && r.getStartedAt().isBefore(cutoff)) {
                r.setStatus(BackupRecordEntity.STATUS_FAILED);
                r.setFinishedAt(Instant.now());
                r.setErrorMessage("备份进程中断（RUNNING 超时残留，标记失败）");
                recordRepo.save(r);
                log.warn("补标中断的备份记录: record={}", r.getId());
            }
        }
    }

    private void finish(BackupRecordEntity record, String status, String errorMessage) {
        record.setStatus(status);
        record.setErrorMessage(errorMessage);
        record.setFinishedAt(Instant.now());
        record.setDurationMs(Duration.between(record.getStartedAt(), record.getFinishedAt()).toMillis());
        recordRepo.save(record);
    }

    /** 失败告警：backup.failed（P1，entityId=记录 ID 带去重窗口）；成功不发通知。 */
    void notifyFailed(BackupRecordEntity record) {
        emit(NotificationLevel.P1, "backup.failed",
                "数据库备份失败 #" + record.getId(),
                "文件 " + (record.getFileName() != null ? record.getFileName() : "-")
                        + "；原因: " + record.getErrorMessage(),
                String.valueOf(record.getId()));
    }

    void emit(NotificationLevel level, String eventType, String title, String body, String entityId) {
        try {
            NotificationService service = notificationService.getIfAvailable();
            if (service != null) {
                service.emit(new NotificationDraft(level, eventType, title, body,
                        "backup", entityId, null, List.of()));
            }
        } catch (Exception e) {
            log.warn("备份通知发送失败(忽略): {}", e.getMessage());
        }
    }

    /** 上次执行报告落库（设置页展示）。 */
    private void persistReport(BackupRecordEntity record, BackupConfigEntity config) {
        try {
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("recordId", record.getId());
            report.put("trigger", record.getTriggerType());
            report.put("status", record.getStatus());
            report.put("fileName", record.getFileName());
            report.put("sizeBytes", record.getSizeBytes());
            report.put("sha256", record.getSha256());
            report.put("transferStatus", record.getTransferStatus());
            report.put("durationMs", record.getDurationMs());
            report.put("errorMessage", record.getErrorMessage());
            report.put("finishedAt", String.valueOf(record.getFinishedAt()));
            config.setLastReport(mapper.writeValueAsString(report));
            configRepo.save(config);
        } catch (Exception e) {
            log.debug("备份报告落库失败(忽略): {}", e.getMessage());
        }
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(OutputStreamNull.INSTANCE);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void deleteQuietly(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.debug("删除文件失败(忽略): {} {}", p, e.getMessage());
        }
    }

    /** DigestInputStream 的空输出接收端。 */
    private static final class OutputStreamNull extends java.io.OutputStream {
        static final OutputStreamNull INSTANCE = new OutputStreamNull();

        @Override
        public void write(int b) {
        }
    }
}
