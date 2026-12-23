package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import com.devmind.common.exception.DevMindException;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-04~07：执行器状态机——PgDumpRunner 假实现注入驱动各分支
 * （dump 失败 / 校验失败 / 成功 + 月度归档 / 保留清理），失败落库 + backup.failed 通知；
 * 触发侧互斥（409）与非 PG 禁用判定。
 */
class BackupExecutionServiceTest {

    @TempDir
    Path backupDir;

    private BackupTestFakes.FakeConfigRepo configRepo;
    private BackupTestFakes.FakeRecordRepo recordRepo;
    private FakePgDumpRunner pgDumpRunner;
    private BackupConfigService configService;
    private TestableExecutionService service;

    /** 记录发出的通知（eventType）。 */
    static class TestableExecutionService extends BackupExecutionService {
        final List<String> events = new ArrayList<>();

        TestableExecutionService(BackupConfigService configService,
                                 com.devmind.backup.repository.BackupConfigRepository configRepo,
                                 com.devmind.backup.repository.BackupRecordRepository recordRepo,
                                 PgDumpRunner pgDumpRunner,
                                 BackupTransferService transferService) {
            super(configRepo, recordRepo, configService, pgDumpRunner, transferService,
                    nullNotificationProvider(), JsonMapper.builder().build());
        }

        @Override
        void emit(NotificationLevel level, String eventType, String title, String body, String entityId) {
            events.add(eventType);
        }

        private static ObjectProvider<NotificationService> nullNotificationProvider() {
            return BackupTestFakes.proxy(ObjectProvider.class, (p, m, args) -> switch (m.getName()) {
                case "getIfAvailable" -> null;
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }
    }

    /** pg_dump 假实现：成功时写出非空产物文件（执行器要算 sha256）。 */
    static class FakePgDumpRunner extends PgDumpRunner {
        boolean dumpOk = true;
        boolean listOk = true;

        @Override
        public ExecResult pgDump(String pgDumpPath, PgDatasource ds, Path output, Duration timeout) {
            if (!dumpOk) {
                return new ExecResult(1, "pg_dump: error: connection failed", false);
            }
            try {
                Files.writeString(output, "fake-pg_dump-custom-format-content");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            return new ExecResult(0, "", false);
        }

        @Override
        public ExecResult pgRestoreList(String pgDumpPath, Path file, Duration timeout) {
            return listOk ? new ExecResult(0, ";\n; Archive listing\n;", false)
                    : new ExecResult(1, "pg_restore: error: unrecognized file format", false);
        }
    }

    @BeforeEach
    void setUp() {
        configRepo = new BackupTestFakes.FakeConfigRepo();
        recordRepo = new BackupTestFakes.FakeRecordRepo();
        pgDumpRunner = new FakePgDumpRunner();
        configService = new BackupConfigService(configRepo.repo(),
                BackupTestFakes.pgEnv(backupDir.toString()));
        service = new TestableExecutionService(configService, configRepo.repo(), recordRepo.repo(),
                pgDumpRunner, newTransferService());
    }

    /** 传输服务（NONE 语义下本类用例不触发实际传输）。 */
    private BackupTransferService newTransferService() {
        return new BackupTransferService(pgDumpRunner, recordRepo.repo(), BackupTestFakes.nullProvider());
    }

    /** 造一条 RUNNING 记录并同步驱动执行本体。 */
    private BackupRecordEntity runExecute() {
        BackupRecordEntity record = recordRepo.newRecord(BackupRecordEntity.STATUS_RUNNING, Instant.now());
        record = recordRepo.repo().save(record);
        service.execute(record.getId());
        return recordRepo.store.get(record.getId());
    }

    @Test
    void successPathMarksSuccessAndNotifiesNothing() {
        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.STATUS_SUCCESS, record.getStatus());
        assertEquals(BackupRecordEntity.VERIFY_OK, record.getVerifyStatus());
        assertNotNull(record.getFileName());
        assertTrue(Files.exists(Path.of(record.getFilePath())));
        assertEquals(64, record.getSha256().length());
        assertTrue(record.getSizeBytes() > 0);
        assertNotNull(record.getDurationMs());
        // 成功不发通知；lastSuccessAt 已更新
        assertTrue(service.events.isEmpty());
        assertNotNull(configService.entityOrDefault().getLastSuccessAt());
        assertNotNull(configService.entityOrDefault().getLastReport());
    }

    @Test
    void firstSuccessOfMonthBecomesMonthlyArchive() {
        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.TYPE_MONTHLY_ARCHIVE, record.getBackupType());
        assertTrue(record.getFileName().contains("-monthly"));
        assertTrue(Files.exists(Path.of(record.getFilePath())));
    }

    @Test
    void secondSuccessOfMonthStaysDaily() {
        // 预置本月已有归档
        BackupRecordEntity archive = recordRepo.newRecord(BackupRecordEntity.STATUS_SUCCESS,
                Instant.now().minus(2, ChronoUnit.DAYS));
        archive.setBackupType(BackupRecordEntity.TYPE_MONTHLY_ARCHIVE);
        archive.setFinishedAt(Instant.now().minus(2, ChronoUnit.DAYS));
        recordRepo.repo().save(archive);

        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.TYPE_DAILY, record.getBackupType());
        assertFalse(record.getFileName().contains("-monthly"));
    }

    @Test
    void archiveDisabledWhenArchiveMonthsZero() {
        BackupConfigEntity config = configService.entityOrDefault();
        config.setArchiveMonths(0);
        configRepo.store.put(config.getId(), config);

        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.TYPE_DAILY, record.getBackupType());
    }

    @Test
    void dumpFailureMarksFailedAndNotifies() {
        pgDumpRunner.dumpOk = false;
        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.STATUS_FAILED, record.getStatus());
        assertTrue(record.getErrorMessage().contains("pg_dump"));
        // 失败产物清理
        assertFalse(Files.exists(Path.of(record.getFilePath())));
        assertEquals(List.of("backup.failed"), service.events);
        assertNull(configService.entityOrDefault().getLastSuccessAt());
    }

    @Test
    void listVerifyFailureMarksVerifyFailedAndNotifies() {
        pgDumpRunner.listOk = false;
        BackupRecordEntity record = runExecute();
        assertEquals(BackupRecordEntity.STATUS_VERIFY_FAILED, record.getStatus());
        assertEquals(BackupRecordEntity.VERIFY_FAILED, record.getVerifyStatus());
        assertTrue(record.getErrorMessage().contains("pg_restore --list"));
        assertEquals(List.of("backup.failed"), service.events);
    }

    @Test
    void manualTriggerRejectsWhenRunning() {
        recordRepo.repo().save(recordRepo.newRecord(BackupRecordEntity.STATUS_RUNNING, Instant.now()));
        DevMindException e = assertThrows(DevMindException.class, service::triggerManual);
        assertEquals(409, e.getErrorCode().getStatus());
    }

    @Test
    void staleRunningRecordIsFailedAndAllowsNewTrigger() {
        BackupRecordEntity stale = recordRepo.newRecord(BackupRecordEntity.STATUS_RUNNING,
                Instant.now().minus(2, ChronoUnit.HOURS));
        recordRepo.repo().save(stale);
        // 陈旧 RUNNING 被补标 FAILED，不再阻塞新触发
        var view = service.triggerManual();
        assertEquals(BackupRecordEntity.STATUS_RUNNING, view.status());
        assertEquals(BackupRecordEntity.STATUS_FAILED, recordRepo.store.get(stale.getId()).getStatus());
    }

    @Test
    void manualTriggerRejectsNonPostgres() {
        BackupConfigService h2ConfigService = new BackupConfigService(configRepo.repo(),
                BackupTestFakes.h2Env(backupDir.toString()));
        TestableExecutionService h2Service = new TestableExecutionService(h2ConfigService,
                configRepo.repo(), recordRepo.repo(), pgDumpRunner, newTransferService());
        DevMindException e = assertThrows(DevMindException.class, h2Service::triggerManual);
        assertEquals(400, e.getErrorCode().getStatus());
    }

    @Test
    void retentionDeletesExpiredDailyButKeepsArchive() throws IOException {
        BackupConfigEntity config = configService.entityOrDefault();
        config.setRetentionDays(14);
        config.setArchiveMonths(6);
        configRepo.store.put(config.getId(), config);

        Instant now = Instant.now();
        // 超龄日常（20 天前）→ 删
        BackupRecordEntity oldDaily = successRecord("devmind-20261203-030000.dump", now.minus(20, ChronoUnit.DAYS), false);
        // 有效期内日常（5 天前）→ 留
        BackupRecordEntity newDaily = successRecord("devmind-20261218-030000.dump", now.minus(5, ChronoUnit.DAYS), false);
        // 超龄归档（7 个月前）→ 删
        BackupRecordEntity oldArchive = successRecord("devmind-20260501-030000-monthly.dump", now.minus(210, ChronoUnit.DAYS), true);
        // 归档豁免日留存：30 天前的归档在 retentionDays=14 下仍保留
        BackupRecordEntity exemptArchive = successRecord("devmind-20261123-030000-monthly.dump", now.minus(30, ChronoUnit.DAYS), true);

        service.applyRetention(config);

        assertFalse(recordRepo.store.containsKey(oldDaily.getId()));
        assertFalse(Files.exists(Path.of(oldDaily.getFilePath())));
        assertTrue(recordRepo.store.containsKey(newDaily.getId()));
        assertTrue(Files.exists(Path.of(newDaily.getFilePath())));
        assertFalse(recordRepo.store.containsKey(oldArchive.getId()));
        assertTrue(recordRepo.store.containsKey(exemptArchive.getId()));
        assertTrue(Files.exists(Path.of(exemptArchive.getFilePath())));
    }

    private BackupRecordEntity successRecord(String fileName, Instant finishedAt, boolean archive) throws IOException {
        Path file = backupDir.resolve(fileName);
        Files.writeString(file, "content-" + fileName);
        BackupRecordEntity r = recordRepo.newRecord(BackupRecordEntity.STATUS_SUCCESS, finishedAt);
        r.setBackupType(archive ? BackupRecordEntity.TYPE_MONTHLY_ARCHIVE : BackupRecordEntity.TYPE_DAILY);
        r.setFileName(fileName);
        r.setFilePath(file.toString());
        r.setFinishedAt(finishedAt);
        return recordRepo.repo().save(r);
    }
}
