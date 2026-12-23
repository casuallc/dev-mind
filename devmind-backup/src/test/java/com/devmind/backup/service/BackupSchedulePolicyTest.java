package com.devmind.backup.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-02/FR-03：调度判定纯函数——enabled/runHour 命中/lastSuccessAt 今日判重/超期 36h。
 */
class BackupSchedulePolicyTest {

    private static final ZonedDateTime NOW =
            ZonedDateTime.of(2026, 12, 23, 3, 30, 0, 0, ZoneId.systemDefault());

    @Test
    void triggerOnlyWhenEnabledHourMatchedAndNotSucceededToday() {
        Instant yesterday = NOW.toInstant().minusSeconds(24 * 3600);
        // 命中：enabled + 小时匹配 + 昨天才成功
        assertTrue(BackupSchedulePolicy.shouldTrigger(true, 3, yesterday, NOW));
        // 从未成功过也触发
        assertTrue(BackupSchedulePolicy.shouldTrigger(true, 3, null, NOW));
        // 未启用不触发
        assertFalse(BackupSchedulePolicy.shouldTrigger(false, 3, yesterday, NOW));
        // 小时不匹配不触发
        assertFalse(BackupSchedulePolicy.shouldTrigger(true, 4, yesterday, NOW));
        // 今日已成功不重复触发（同小时多次 tick 幂等）
        Instant todayEarlier = NOW.toInstant().minusSeconds(1800);
        assertFalse(BackupSchedulePolicy.shouldTrigger(true, 3, todayEarlier, NOW));
    }

    @Test
    void overdueAfter36Hours() {
        // 从未成功 → 超期
        assertTrue(BackupSchedulePolicy.isOverdue(null, NOW.toInstant()));
        // 35h 前成功 → 未超期
        assertFalse(BackupSchedulePolicy.isOverdue(NOW.toInstant().minusSeconds(35L * 3600), NOW.toInstant()));
        // 37h 前成功 → 超期（24h 周期 × 1.5）
        assertTrue(BackupSchedulePolicy.isOverdue(NOW.toInstant().minusSeconds(37L * 3600), NOW.toInstant()));
    }

    @Test
    void nextRunAtRollsToTomorrowWhenPassed() {
        // runHour 未过 → 今天
        ZonedDateTime today = BackupSchedulePolicy.nextRunAt(4, NOW);
        assertEquals(4, today.getHour());
        assertEquals(NOW.toLocalDate(), today.toLocalDate());
        // runHour 已过 → 明天
        ZonedDateTime next = BackupSchedulePolicy.nextRunAt(2, NOW);
        assertEquals(NOW.toLocalDate().plusDays(1), next.toLocalDate());
        assertEquals(2, next.getHour());
    }
}
