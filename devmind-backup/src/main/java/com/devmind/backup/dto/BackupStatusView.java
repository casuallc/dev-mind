package com.devmind.backup.dto;

import java.time.Instant;

/**
 * 备份状态聚合视图（CAP-125 FR-08）：设置页状态卡。
 *
 * @param postgresql   当前数据源是否 PostgreSQL（false 时能力不可用，页面整页置灰）
 * @param nextRunAt    下次预计执行时间（enabled 且 PG 时给出；否则 null）
 * @param overdue      超期标记：lastSuccessAt 距今超过 36h（或从未成功）
 */
public record BackupStatusView(
        Boolean enabled,
        Boolean postgresql,
        Instant lastSuccessAt,
        Long lastSuccessSizeBytes,
        Long lastSuccessDurationMs,
        Instant nextRunAt,
        Boolean overdue,
        Long runningRecordId) {
}
