package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.service.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-02/FR-03：tick 判定——enabled/runHour/lastSuccessAt 今日判重、非 PG 跳过、
 * 超期 36h 发 backup.overdue（entityId 固定串）。
 */
class BackupScheduledTaskTest {

    @TempDir
    Path backupDir;

    private BackupTestFakes.FakeConfigRepo configRepo;
    private BackupTestFakes.FakeRecordRepo recordRepo;
    private BackupConfigService configService;
    private CapturingExecutionService execution;
    private BackupScheduledTask task;

    static class CapturingExecutionService extends BackupExecutionService {
        boolean scheduledTriggered = false;
        final List<String> events = new ArrayList<>();

        CapturingExecutionService(BackupConfigService configService,
                                  com.devmind.backup.repository.BackupConfigRepository configRepo,
                                  com.devmind.backup.repository.BackupRecordRepository recordRepo) {
            super(configRepo, recordRepo, configService, new PgDumpRunner(),
                    new BackupTransferService(new PgDumpRunner(), recordRepo, BackupTestFakes.nullProvider()),
                    nullProvider(), JsonMapper.builder().build());
        }

        private static ObjectProvider<NotificationService> nullProvider() {
            return BackupTestFakes.proxy(ObjectProvider.class, (p, m, args) ->
                    "getIfAvailable".equals(m.getName()) ? null : null);
        }

        @Override
        public boolean triggerScheduled() {
            scheduledTriggered = true;
            return true;
        }

        @Override
        void emit(NotificationLevel level, String eventType, String title, String body, String entityId) {
            events.add(eventType);
        }
    }

    @BeforeEach
    void setUp() {
        configRepo = new BackupTestFakes.FakeConfigRepo();
        recordRepo = new BackupTestFakes.FakeRecordRepo();
        configService = new BackupConfigService(configRepo.repo(),
                BackupTestFakes.pgEnv(backupDir.toString()));
        execution = new CapturingExecutionService(configService, configRepo.repo(), recordRepo.repo());
        task = new BackupScheduledTask(configService, execution);
    }

    private BackupConfigEntity config(boolean enabled, int runHour, Instant lastSuccessAt) {
        BackupConfigEntity c = configService.entityOrDefault();
        c.setEnabled(enabled);
        c.setRunHour(runHour);
        c.setLastSuccessAt(lastSuccessAt);
        configRepo.store.put(c.getId(), c);
        return c;
    }

    @Test
    void triggersWhenHourMatchesAndNotSucceededToday() {
        int currentHour = ZonedDateTime.now().getHour();
        config(true, currentHour, Instant.now().minus(2, ChronoUnit.DAYS));
        assertTrue(task.tickOnce());
        assertTrue(execution.scheduledTriggered);
    }

    @Test
    void skipsWhenHourMismatched() {
        int otherHour = (ZonedDateTime.now().getHour() + 1) % 24;
        config(true, otherHour, Instant.now().minus(2, ChronoUnit.DAYS));
        assertFalse(task.tickOnce());
        assertFalse(execution.scheduledTriggered);
    }

    @Test
    void skipsWhenDisabled() {
        config(false, ZonedDateTime.now().getHour(), Instant.now().minus(2, ChronoUnit.DAYS));
        assertFalse(task.tickOnce());
        assertFalse(execution.scheduledTriggered);
        // 未启用不做超期告警
        assertTrue(execution.events.isEmpty());
    }

    @Test
    void skipsWhenSucceededToday() {
        config(true, ZonedDateTime.now().getHour(), Instant.now().minus(30, ChronoUnit.MINUTES));
        assertFalse(task.tickOnce());
        assertFalse(execution.scheduledTriggered);
    }

    @Test
    void overdueEmitsOncePerTick() {
        int otherHour = (ZonedDateTime.now().getHour() + 1) % 24;
        // 48h 未成功 → 超期告警（即使本轮不触发备份）
        config(true, otherHour, Instant.now().minus(48, ChronoUnit.HOURS));
        assertFalse(task.tickOnce());
        assertEquals(List.of("backup.overdue"), execution.events);
        // 从未成功也告警
        execution.events.clear();
        config(true, otherHour, null);
        task.tickOnce();
        assertEquals(List.of("backup.overdue"), execution.events);
    }

    @Test
    void nonPostgresSkipsSilently() {
        BackupConfigService h2ConfigService = new BackupConfigService(configRepo.repo(),
                BackupTestFakes.h2Env(backupDir.toString()));
        BackupScheduledTask h2Task = new BackupScheduledTask(h2ConfigService, execution);
        config(true, ZonedDateTime.now().getHour(), null);
        assertFalse(h2Task.tickOnce());
        assertFalse(execution.scheduledTriggered);
        assertTrue(execution.events.isEmpty());
    }
}
