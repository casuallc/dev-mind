package com.devmind.backup.dto;

import java.time.Instant;

/**
 * 备份策略配置视图（CAP-125 FR-01）：GET 无配置行返回默认值不落库；PUT upsert 单行。
 *
 * <p>Jackson 3 红线：请求 DTO 布尔字段一律 Boolean 包装（null→primitive 直接抛错）。</p>
 */
public record BackupConfigView(
        Boolean enabled,
        Integer runHour,
        Integer retentionDays,
        Integer archiveMonths,
        String pgDumpPath,
        Boolean verifyRestore,
        String targetType,
        String targetDir,
        String sshHost,
        Integer sshPort,
        String sshUser,
        Instant lastRunAt,
        Instant lastSuccessAt,
        String lastReport) {
}
