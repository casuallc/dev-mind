package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.notification.model.NotificationLevel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * CAP-125 FR-02/FR-03：备份调度——固定每小时 tick，是否执行由 DB 配置判定
 * （enabled 且当前小时 == runHour 且 lastSuccessAt 不在今天），策略改动即时生效无需重启；
 * tick 同时做超期巡检（lastSuccessAt 距今超 36h 发一次 backup.overdue，entityId 固定串
 * + 通知中心去重窗口兜底，不刷屏）。非 PG 数据源整轮跳过。
 */
@Component
public class BackupScheduledTask {

    private static final Logger log = LoggerFactory.getLogger(BackupScheduledTask.class);

    /** 超期告警固定 entityId（通知中心按 eventType+entityId 去重窗口内只发一次） */
    static final String OVERDUE_ENTITY_ID = "backup-overdue";

    private final BackupConfigService configService;
    private final BackupExecutionService executionService;

    public BackupScheduledTask(BackupConfigService configService, BackupExecutionService executionService) {
        this.configService = configService;
        this.executionService = executionService;
    }

    @Scheduled(fixedDelay = 3_600_000, initialDelay = 300_000)
    public void tick() {
        try {
            tickOnce();
        } catch (Exception e) {
            log.warn("数据库备份 tick 异常（下轮重试）: {}", e.getMessage());
        }
    }

    /** tick 本体（包可见便于单测同步驱动）。返回是否触发了备份。 */
    boolean tickOnce() {
        BackupConfigEntity config = configService.entityOrDefault();
        if (configService.postgresDatasource() == null) {
            return false; // 非 PG 数据源：能力不可用，静默跳过（status 接口/页面有明示）
        }
        boolean enabled = config.getEnabled() == null || config.getEnabled();
        ZonedDateTime now = ZonedDateTime.now(ZoneId.systemDefault());
        int runHour = config.getRunHour() != null ? config.getRunHour() : BackupConfigService.DEFAULT_RUN_HOUR;

        // 超期巡检：启用状态下超过 36h 未成功 → 告警一次（去重窗口内不重发）
        if (enabled && BackupSchedulePolicy.isOverdue(config.getLastSuccessAt(), Instant.now())) {
            executionService.emit(NotificationLevel.P1, "backup.overdue",
                    "数据库备份超期未成功",
                    "距上次成功备份已超过 36 小时（RPO 目标 24h），请检查设置页「数据备份」的执行记录与告警",
                    OVERDUE_ENTITY_ID);
        }

        if (!BackupSchedulePolicy.shouldTrigger(enabled, runHour, config.getLastSuccessAt(), now)) {
            return false;
        }
        return executionService.triggerScheduled();
    }
}
