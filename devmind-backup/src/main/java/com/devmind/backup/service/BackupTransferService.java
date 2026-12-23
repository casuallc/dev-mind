package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import com.devmind.backup.repository.BackupRecordRepository;
import com.devmind.notification.dto.NotificationDraft;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.service.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * CAP-125 FR-11~13（M2）：备份产物传输到独立存储——LOCAL_DIR（挂载盘）与 SSH（scp）。
 *
 * <p>传输链：复制/scp → 对端重算 SHA-256 与备份时落库值比对（防截断/坏盘静默成功）
 * → 远端保留清理。传输失败不改备份主状态（记录保持 SUCCESS），只落
 * transfer_status=FAILED + 发 backup.transfer_failed（P1），可经 POST /{id}/transfer 重试。</p>
 *
 * <p>远端清理红线：只删 {@code devmind-*.dump} 前缀且能解析出时间戳的文件
 * （{@link BackupRetentionPolicy#isExpiredFile}），月度归档按 archiveMonths 豁免，
 * 防误删目标目录里的他人文件。</p>
 *
 * <p>SSH 只用既有密钥免密（BatchMode=yes，禁密码交互）；目标目录/主机/用户不允许
 * 引号与 shell 元字符（配置保存时联表校验，本类再兜底一次）。</p>
 */
@Service
public class BackupTransferService {

    private static final Logger log = LoggerFactory.getLogger(BackupTransferService.class);

    static final Duration SCP_TIMEOUT = Duration.ofMinutes(30);
    static final Duration SSH_OP_TIMEOUT = Duration.ofMinutes(5);

    private final PgDumpRunner runner;
    private final BackupRecordRepository recordRepo;
    private final ObjectProvider<NotificationService> notificationService;

    public BackupTransferService(PgDumpRunner runner,
                                 BackupRecordRepository recordRepo,
                                 ObjectProvider<NotificationService> notificationService) {
        this.runner = runner;
        this.recordRepo = recordRepo;
        this.notificationService = notificationService;
    }

    /**
     * 备份成功后按目标类型传输（执行器与重试端点共用）。NONE 直返；
     * 失败落 transferStatus=FAILED + 通知，成功落 OK + transferTarget 并做远端保留清理。
     */
    public void transfer(BackupRecordEntity record, BackupConfigEntity config) {
        String targetType = config.getTargetType() == null ? BackupConfigEntity.TARGET_NONE : config.getTargetType();
        if (BackupConfigEntity.TARGET_NONE.equals(targetType)) {
            return;
        }
        record.setTransferStatus(BackupRecordEntity.TRANSFER_PENDING);
        recordRepo.save(record);
        try {
            Path source = record.getFilePath() != null ? Path.of(record.getFilePath()) : null;
            if (source == null || !Files.exists(source)) {
                throw new TransferException("本地备份产物不存在: " + record.getFilePath());
            }
            if (BackupConfigEntity.TARGET_LOCAL_DIR.equals(targetType)) {
                transferLocalDir(record, config, source);
            } else if (BackupConfigEntity.TARGET_SSH.equals(targetType)) {
                transferSsh(record, config, source);
            } else {
                throw new TransferException("未知传输目标类型: " + targetType);
            }
            record.setTransferStatus(BackupRecordEntity.TRANSFER_OK);
            record.setErrorMessage(null);
            recordRepo.save(record);
            log.info("备份传输完成: record={} target={}", record.getId(), record.getTransferTarget());
        } catch (TransferException e) {
            record.setTransferStatus(BackupRecordEntity.TRANSFER_FAILED);
            record.setErrorMessage("传输失败: " + e.getMessage());
            recordRepo.save(record);
            log.warn("备份传输失败: record={} err={}", record.getId(), e.getMessage());
            notifyTransferFailed(record);
        } catch (IOException e) {
            record.setTransferStatus(BackupRecordEntity.TRANSFER_FAILED);
            record.setErrorMessage("传输失败: " + e.getMessage());
            recordRepo.save(record);
            log.warn("备份传输 IO 异常: record={} err={}", record.getId(), e.getMessage());
            notifyTransferFailed(record);
        }
    }

    /** LOCAL_DIR：复制到挂载目录 + 对端重算 sha256 比对；随后按保留策略收敛目标目录。 */
    private void transferLocalDir(BackupRecordEntity record, BackupConfigEntity config, Path source)
            throws IOException, TransferException {
        Path dir = Path.of(config.getTargetDir());
        Files.createDirectories(dir);
        Path dest = dir.resolve(record.getFileName());
        Files.copy(source, dest, StandardCopyOption.REPLACE_EXISTING);
        String copied = sha256(dest);
        if (!copied.equals(record.getSha256())) {
            deleteQuietly(dest);
            throw new TransferException("目标目录副本 SHA-256 校验不一致（拷贝损坏或磁盘故障）: " + dest);
        }
        record.setTransferTarget(dir.toAbsolutePath().toString());
        applyLocalDirRetention(dir, config);
    }

    /** SSH：scp 上传 → 对端 sha256sum 比对 → 远端保留清理（仅 devmind-*.dump）。 */
    private void transferSsh(BackupRecordEntity record, BackupConfigEntity config, Path source)
            throws TransferException {
        assertShellSafe(config);
        String remote = sshTarget(config);
        String remoteFile = config.getTargetDir() + "/" + record.getFileName();

        PgDumpRunner.ExecResult scp = runner.runPlain(buildScpCommand(config, source), SCP_TIMEOUT);
        if (!scp.ok()) {
            throw new TransferException("scp 上传失败" + scp.failureReason());
        }
        PgDumpRunner.CapturedResult sum = runner.runCapture(
                buildSshCommand(config, "sha256sum '" + remoteFile + "'"), SSH_OP_TIMEOUT);
        if (!sum.ok()) {
            throw new TransferException("远端 sha256sum 校验执行失败" + sum.failureReason());
        }
        String remoteHash = firstToken(sum.stdout());
        if (remoteHash == null || !remoteHash.equals(record.getSha256())) {
            runner.runPlain(buildSshCommand(config, "rm -f -- '" + remoteFile + "'"), SSH_OP_TIMEOUT);
            throw new TransferException("远端副本 SHA-256 校验不一致（传输损坏），已删除远端残件");
        }
        record.setTransferTarget(remote + ":" + config.getTargetDir());
        applySshRetention(config);
    }

    // ------------------------------------------------------------------
    // 命令构造（包可见，单测钉死前缀约束与引号形态）
    // ------------------------------------------------------------------

    static List<String> buildScpCommand(BackupConfigEntity config, Path source) {
        List<String> cmd = new ArrayList<>(List.of("scp", "-P", String.valueOf(sshPort(config))));
        cmd.addAll(SSH_BASE_OPTS);
        cmd.add(source.toAbsolutePath().toString());
        cmd.add(sshTarget(config) + ":" + config.getTargetDir() + "/");
        return List.copyOf(cmd);
    }

    static List<String> buildSshCommand(BackupConfigEntity config, String remoteCommand) {
        List<String> cmd = new ArrayList<>(List.of("ssh", "-p", String.valueOf(sshPort(config))));
        cmd.addAll(SSH_BASE_OPTS);
        cmd.add(sshTarget(config));
        cmd.add(remoteCommand);
        return List.copyOf(cmd);
    }

    /** 远端列目录命令：只列目标目录，自管前缀过滤在客户端做（ls 对非自管文件也可见但不删）。 */
    static List<String> buildRemoteListCommand(BackupConfigEntity config) {
        return buildSshCommand(config, "ls -1 '" + config.getTargetDir() + "'");
    }

    /** 远端删除命令：逐个单引号包裹；调用方保证 names 已过 {@link #cleanupTargets}。 */
    static List<String> buildRemoteDeleteCommand(BackupConfigEntity config, List<String> fileNames) {
        StringBuilder sb = new StringBuilder("cd '").append(config.getTargetDir()).append("' && rm -f --");
        for (String name : fileNames) {
            sb.append(" '").append(name).append("'");
        }
        return buildSshCommand(config, sb.toString());
    }

    /**
     * 远端/挂载目录清理候选：仅 devmind-*.dump 且按保留策略过期的文件。
     * 解析不出时间戳、非自管前缀的一律不删（宁留不错删）。
     */
    static List<String> cleanupTargets(List<String> remoteFileNames,
                                       LocalDateTime now, int retentionDays, int archiveMonths) {
        List<String> targets = new ArrayList<>();
        for (String name : remoteFileNames) {
            String n = name == null ? "" : name.trim();
            if (BackupRetentionPolicy.isExpiredFile(n, now, retentionDays, archiveMonths)) {
                targets.add(n);
            }
        }
        return targets;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private static final List<String> SSH_BASE_OPTS = List.of(
            "-o", "BatchMode=yes",
            "-o", "ConnectTimeout=15",
            "-o", "StrictHostKeyChecking=accept-new");

    private void applyLocalDirRetention(Path dir, BackupConfigEntity config) {
        LocalDateTime now = LocalDateTime.now(ZoneId.systemDefault());
        try (Stream<Path> files = Files.list(dir)) {
            List<String> names = files.filter(Files::isRegularFile)
                    .map(p -> p.getFileName().toString())
                    .toList();
            for (String name : cleanupTargets(names, now, retentionDays(config), archiveMonths(config))) {
                deleteQuietly(dir.resolve(name));
                log.info("目标目录保留清理: {} ({})", name, dir);
            }
        } catch (IOException e) {
            log.warn("目标目录保留清理失败(不阻断): {} {}", dir, e.getMessage());
        }
    }

    private void applySshRetention(BackupConfigEntity config) {
        LocalDateTime now = LocalDateTime.now(ZoneId.systemDefault());
        PgDumpRunner.CapturedResult ls = runner.runCapture(buildRemoteListCommand(config), SSH_OP_TIMEOUT);
        if (!ls.ok()) {
            log.warn("远端目录列举失败，跳过远端保留清理(不阻断){}", ls.failureReason());
            return;
        }
        List<String> names = ls.stdout() == null ? List.of() : List.of(ls.stdout().split("\\R"));
        List<String> targets = cleanupTargets(names, now, retentionDays(config), archiveMonths(config));
        if (targets.isEmpty()) {
            return;
        }
        PgDumpRunner.ExecResult rm = runner.runPlain(buildRemoteDeleteCommand(config, targets), SSH_OP_TIMEOUT);
        if (rm.ok()) {
            log.info("远端保留清理 {} 份: {}", targets.size(), targets);
        } else {
            log.warn("远端保留清理失败(不阻断){}", rm.failureReason());
        }
    }

    /** 失败告警：backup.transfer_failed（P1，entityId=记录 ID 带去重窗口）。 */
    void notifyTransferFailed(BackupRecordEntity record) {
        try {
            NotificationService service = notificationService.getIfAvailable();
            if (service != null) {
                service.emit(new NotificationDraft(NotificationLevel.P1, "backup.transfer_failed",
                        "备份传输失败 #" + record.getId(),
                        "文件 " + (record.getFileName() != null ? record.getFileName() : "-")
                                + "；原因: " + record.getErrorMessage(),
                        "backup", String.valueOf(record.getId()), null, List.of()));
            }
        } catch (Exception e) {
            log.warn("传输失败通知发送失败(忽略): {}", e.getMessage());
        }
    }

    private static void assertShellSafe(BackupConfigEntity config) throws TransferException {
        if (hasShellUnsafe(config.getTargetDir()) || hasShellUnsafe(config.getSshHost())
                || hasShellUnsafe(config.getSshUser())) {
            throw new TransferException("SSH 目标配置含不安全字符（引号/空白/元字符），请修正配置");
        }
    }

    static boolean hasShellUnsafe(String s) {
        if (s == null) {
            return true;
        }
        for (char c : s.toCharArray()) {
            if (Character.isWhitespace(c) || "'\"`\\$;|&<>\n\r".indexOf(c) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static String sshTarget(BackupConfigEntity config) {
        return config.getSshUser() + "@" + config.getSshHost();
    }

    private static int sshPort(BackupConfigEntity config) {
        return config.getSshPort() != null ? config.getSshPort() : BackupConfigService.DEFAULT_SSH_PORT;
    }

    private static int retentionDays(BackupConfigEntity config) {
        return config.getRetentionDays() != null ? config.getRetentionDays()
                : BackupConfigService.DEFAULT_RETENTION_DAYS;
    }

    private static int archiveMonths(BackupConfigEntity config) {
        return config.getArchiveMonths() != null ? config.getArchiveMonths()
                : BackupConfigService.DEFAULT_ARCHIVE_MONTHS;
    }

    private static String firstToken(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        int sp = t.indexOf(' ');
        return sp < 0 ? t : t.substring(0, sp);
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new DigestInputStream(Files.newInputStream(file), digest)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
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

    /** 传输失败（信息已组织成一句人话，进 errorMessage 与通知）。 */
    static final class TransferException extends Exception {
        TransferException(String message) {
            super(message);
        }
    }
}
