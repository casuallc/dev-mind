package com.devmind.backup.service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * CAP-125 FR-02/FR-03：调度判定纯函数（小时 tick + DB 配置比对，同 CAP-114 模式）——
 * 单测直接驱动（runHour 命中/lastSuccessAt 判重/超期 36h）。
 */
public final class BackupSchedulePolicy {

    /** 超期阈值：24h 备份周期 × 1.5 */
    public static final Duration OVERDUE_AFTER = Duration.ofHours(36);

    private BackupSchedulePolicy() {
    }

    /**
     * 本次 tick 是否应触发一轮备份：enabled 且当前小时 == runHour 且 lastSuccessAt 不在今天。
     */
    public static boolean shouldTrigger(boolean enabled, int runHour, Instant lastSuccessAt, ZonedDateTime now) {
        if (!enabled) {
            return false;
        }
        if (now.getHour() != runHour) {
            return false;
        }
        return lastSuccessAt == null
                || !LocalDate.ofInstant(lastSuccessAt, ZoneId.systemDefault()).equals(now.toLocalDate());
    }

    /**
     * 是否超期未成功：lastSuccessAt 为空（从未成功）或距今超过 {@link #OVERDUE_AFTER}。
     */
    public static boolean isOverdue(Instant lastSuccessAt, Instant now) {
        return lastSuccessAt == null || lastSuccessAt.isBefore(now.minus(OVERDUE_AFTER));
    }

    /** 下次预计执行时间：今天 runHour 整点，已过则明天（仅展示用）。 */
    public static ZonedDateTime nextRunAt(int runHour, ZonedDateTime now) {
        ZonedDateTime candidate = now.withHour(runHour).withMinute(0).withSecond(0).withNano(0);
        return candidate.isAfter(now) ? candidate : candidate.plusDays(1);
    }
}
