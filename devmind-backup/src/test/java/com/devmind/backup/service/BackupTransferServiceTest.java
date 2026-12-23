package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-11~13（M2）：LOCAL_DIR 复制 + SHA-256 复核、SSH scp/远端校验/远端保留的
 * 命令前缀约束（只碰 devmind-*.dump，月度归档豁免）、传输失败落库 + backup.transfer_failed 通知。
 */
class BackupTransferServiceTest {

    @TempDir
    Path sourceDir;

    @TempDir
    Path targetDir;

    private BackupTestFakes.FakeRecordRepo recordRepo;
    private CapturingTransferService service;

    /** 捕获通知的传输服务（不起真实通知通道）。 */
    static class CapturingTransferService extends BackupTransferService {
        final List<String> events = new ArrayList<>();

        CapturingTransferService(PgDumpRunner runner, com.devmind.backup.repository.BackupRecordRepository repo) {
            super(runner, repo, BackupTestFakes.nullProvider());
        }

        @Override
        void notifyTransferFailed(BackupRecordEntity record) {
            events.add("backup.transfer_failed");
        }
    }

    /** scp/ssh 假实现：脚本化各命令的返回。 */
    static class FakeSshRunner extends PgDumpRunner {
        boolean scpOk = true;
        String sha256Stdout = "";
        String lsStdout = "";
        final List<List<String>> plainCommands = new ArrayList<>();
        final List<List<String>> captureCommands = new ArrayList<>();

        @Override
        public ExecResult runPlain(List<String> command, Duration timeout) {
            plainCommands.add(command);
            return scpOk ? new ExecResult(0, "", false) : new ExecResult(1, "scp: connect failed", false);
        }

        @Override
        public CapturedResult runCapture(List<String> command, Duration timeout) {
            captureCommands.add(command);
            String remote = command.get(command.size() - 1);
            if (remote.startsWith("sha256sum")) {
                return new CapturedResult(0, sha256Stdout, "", false);
            }
            return new CapturedResult(0, lsStdout, "", false);
        }
    }

    @BeforeEach
    void setUp() {
        recordRepo = new BackupTestFakes.FakeRecordRepo();
    }

    private BackupRecordEntity successRecord(Path file, String sha256) {
        BackupRecordEntity r = recordRepo.newRecord(BackupRecordEntity.STATUS_SUCCESS, Instant.now());
        r.setFileName(file.getFileName().toString());
        r.setFilePath(file.toString());
        r.setFinishedAt(Instant.now());
        r.setSha256(sha256);
        return recordRepo.repo().save(r);
    }

    private BackupConfigEntity config(String targetType) {
        BackupConfigEntity c = new BackupConfigEntity();
        c.setTargetType(targetType);
        c.setRetentionDays(14);
        c.setArchiveMonths(6);
        return c;
    }

    // ---------------- NONE ----------------

    @Test
    void noneTargetIsNoop() throws IOException {
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        BackupRecordEntity record = successRecord(file, "abc");
        new CapturingTransferService(new PgDumpRunner(), recordRepo.repo())
                .transfer(record, config(BackupConfigEntity.TARGET_NONE));
        assertEquals(BackupRecordEntity.TRANSFER_NONE, record.getTransferStatus());
    }

    // ---------------- LOCAL_DIR ----------------

    @Test
    void localDirCopiesAndRechecksSha256() throws IOException {
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        BackupRecordEntity record = successRecord(file, BackupTransferService.sha256(file));
        BackupConfigEntity c = config(BackupConfigEntity.TARGET_LOCAL_DIR);
        c.setTargetDir(targetDir.toString());

        service = new CapturingTransferService(new PgDumpRunner(), recordRepo.repo());
        service.transfer(record, c);

        assertEquals(BackupRecordEntity.TRANSFER_OK, record.getTransferStatus());
        assertEquals(targetDir.toAbsolutePath().toString(), record.getTransferTarget());
        assertEquals("dump-content", Files.readString(targetDir.resolve(file.getFileName().toString())));
        assertNull(record.getErrorMessage());
        assertTrue(service.events.isEmpty());
    }

    @Test
    void localDirSha256MismatchFailsDeletesCopyAndNotifies() throws IOException {
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        // 落库 sha256 与文件实际不符 → 复核必然不一致
        BackupRecordEntity record = successRecord(file, "0".repeat(64));
        BackupConfigEntity c = config(BackupConfigEntity.TARGET_LOCAL_DIR);
        c.setTargetDir(targetDir.toString());

        service = new CapturingTransferService(new PgDumpRunner(), recordRepo.repo());
        service.transfer(record, c);

        assertEquals(BackupRecordEntity.TRANSFER_FAILED, record.getTransferStatus());
        assertTrue(record.getErrorMessage().contains("SHA-256"));
        assertFalse(Files.exists(targetDir.resolve(file.getFileName().toString())));
        assertEquals(List.of("backup.transfer_failed"), service.events);
        // 备份主状态不受传输失败影响
        assertEquals(BackupRecordEntity.STATUS_SUCCESS, record.getStatus());
    }

    @Test
    void localDirRetentionOnlyDeletesExpiredManagedFiles() throws IOException {
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        BackupRecordEntity record = successRecord(file, BackupTransferService.sha256(file));
        BackupConfigEntity c = config(BackupConfigEntity.TARGET_LOCAL_DIR);
        c.setTargetDir(targetDir.toString());

        // 目标目录预置：超龄日常（删）/超龄归档（删）/归档豁免期内（留）/非自管文件（留）/解析不出时间（留）
        Files.writeString(targetDir.resolve("devmind-20200101-000000.dump"), "old");
        Files.writeString(targetDir.resolve("devmind-20200101-000000-monthly.dump"), "old-archive");
        Files.writeString(targetDir.resolve("devmind-20261201-030000-monthly.dump"), "archive");
        Files.writeString(targetDir.resolve("other-backup.tar"), "others");
        Files.writeString(targetDir.resolve("devmind-notadate.dump"), "junk");

        service = new CapturingTransferService(new PgDumpRunner(), recordRepo.repo());
        service.transfer(record, c);

        assertEquals(BackupRecordEntity.TRANSFER_OK, record.getTransferStatus());
        assertFalse(Files.exists(targetDir.resolve("devmind-20200101-000000.dump")));
        assertFalse(Files.exists(targetDir.resolve("devmind-20200101-000000-monthly.dump")));
        assertTrue(Files.exists(targetDir.resolve("devmind-20261201-030000-monthly.dump")));
        assertTrue(Files.exists(targetDir.resolve("other-backup.tar")));
        assertTrue(Files.exists(targetDir.resolve("devmind-notadate.dump")));
    }

    // ---------------- SSH 命令构造与清理前缀约束 ----------------

    private BackupConfigEntity sshConfig() {
        BackupConfigEntity c = config(BackupConfigEntity.TARGET_SSH);
        c.setSshHost("10.0.0.9");
        c.setSshPort(2222);
        c.setSshUser("backup");
        c.setTargetDir("/srv/devmind-backups");
        return c;
    }

    @Test
    void cleanupTargetsOnlyExpiredManagedFiles() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 12, 0);
        List<String> remote = List.of(
                "devmind-20261201-030000.dump",          // 22 天前日常 → 删
                "devmind-20261220-030000.dump",          // 3 天前日常 → 留
                "devmind-20260501-030000-monthly.dump",  // 7 个月前归档 → 删
                "devmind-20261201-030000-monthly.dump",  // 本月归档 → 留
                "other-backup.tar",                      // 非自管 → 永不删
                "devmind-notadate.dump",                 // 解析不出时间 → 宁留不错删
                "devmind-20261201-030000.dump; rm -rf /" // 注入形态 → 前缀不符，不删
        );
        List<String> targets = BackupTransferService.cleanupTargets(remote, now, 14, 6);
        assertEquals(List.of("devmind-20261201-030000.dump", "devmind-20260501-030000-monthly.dump"), targets);
    }

    @Test
    void remoteDeleteCommandQuotesEachManagedName() {
        List<String> cmd = BackupTransferService.buildRemoteDeleteCommand(sshConfig(),
                List.of("devmind-20261201-030000.dump"));
        String joined = String.join(" ", cmd);
        assertTrue(joined.startsWith("ssh -p 2222"));
        assertTrue(joined.contains("BatchMode=yes"));
        assertTrue(joined.contains("backup@10.0.0.9"));
        assertTrue(joined.contains("cd '/srv/devmind-backups' && rm -f -- 'devmind-20261201-030000.dump'"));
    }

    @Test
    void scpCommandUsesKeyAuthAndConfiguredPort() throws IOException {
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "x");
        String joined = String.join(" ", BackupTransferService.buildScpCommand(sshConfig(), file));
        assertTrue(joined.startsWith("scp -P 2222"));
        assertTrue(joined.contains("BatchMode=yes"));
        assertTrue(joined.endsWith("backup@10.0.0.9:/srv/devmind-backups/"));
    }

    @Test
    void sshScpFailurePersistsFailedAndNotifies() throws IOException {
        FakeSshRunner runner = new FakeSshRunner();
        runner.scpOk = false;
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        BackupRecordEntity record = successRecord(file, BackupTransferService.sha256(file));

        service = new CapturingTransferService(runner, recordRepo.repo());
        service.transfer(record, sshConfig());

        assertEquals(BackupRecordEntity.TRANSFER_FAILED, record.getTransferStatus());
        assertTrue(record.getErrorMessage().contains("scp"));
        assertEquals(List.of("backup.transfer_failed"), service.events);
    }

    @Test
    void sshRemoteHashMismatchFailsAndDeletesRemoteCopy() throws IOException {
        FakeSshRunner runner = new FakeSshRunner();
        runner.sha256Stdout = "f".repeat(64) + "  /srv/devmind-backups/devmind-20261223-030000.dump";
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        BackupRecordEntity record = successRecord(file, BackupTransferService.sha256(file));

        service = new CapturingTransferService(runner, recordRepo.repo());
        service.transfer(record, sshConfig());

        assertEquals(BackupRecordEntity.TRANSFER_FAILED, record.getTransferStatus());
        assertTrue(record.getErrorMessage().contains("SHA-256"));
        // 删除远端残件的命令已下发
        boolean rmIssued = runner.plainCommands.stream().map(c -> String.join(" ", c))
                .anyMatch(s -> s.contains("rm -f -- '/srv/devmind-backups/devmind-20261223-030000.dump'"));
        assertTrue(rmIssued);
        assertEquals(List.of("backup.transfer_failed"), service.events);
    }

    @Test
    void sshSuccessTransfersAndRunsRemoteRetention() throws IOException {
        FakeSshRunner runner = new FakeSshRunner();
        Path file = sourceDir.resolve("devmind-20261223-030000.dump");
        Files.writeString(file, "dump-content");
        String hash = BackupTransferService.sha256(file);
        runner.sha256Stdout = hash + "  /srv/devmind-backups/devmind-20261223-030000.dump";
        runner.lsStdout = "devmind-20200101-000000.dump\nother.tar\n" + file.getFileName();
        BackupRecordEntity record = successRecord(file, hash);

        service = new CapturingTransferService(runner, recordRepo.repo());
        service.transfer(record, sshConfig());

        assertEquals(BackupRecordEntity.TRANSFER_OK, record.getTransferStatus());
        assertEquals("backup@10.0.0.9:/srv/devmind-backups", record.getTransferTarget());
        assertTrue(service.events.isEmpty());
        // 远端保留：只删超龄自管文件，other.tar 不在删除命令里
        boolean rmOld = runner.plainCommands.stream().map(c -> String.join(" ", c))
                .anyMatch(s -> s.contains("rm -f -- 'devmind-20200101-000000.dump'"));
        boolean touchesOther = runner.plainCommands.stream().map(c -> String.join(" ", c))
                .anyMatch(s -> s.contains("rm") && s.contains("other.tar"));
        assertTrue(rmOld);
        assertFalse(touchesOther);
    }

    @Test
    void shellUnsafeConfigRejected() {
        assertTrue(BackupTransferService.hasShellUnsafe("/srv/my dir"));
        assertTrue(BackupTransferService.hasShellUnsafe("host'name"));
        assertTrue(BackupTransferService.hasShellUnsafe("u;rm"));
        assertTrue(BackupTransferService.hasShellUnsafe(null));
        assertFalse(BackupTransferService.hasShellUnsafe("/srv/devmind-backups"));
        assertFalse(BackupTransferService.hasShellUnsafe("backup-user_01"));
    }
}
