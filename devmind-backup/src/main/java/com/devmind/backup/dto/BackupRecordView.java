package com.devmind.backup.dto;

import com.devmind.backup.entity.BackupRecordEntity;

import java.time.Instant;

/**
 * 备份执行记录视图（分页列表/手动触发返回值）。
 */
public record BackupRecordView(
        Long id,
        String triggerType,
        String backupType,
        String status,
        String fileName,
        Long sizeBytes,
        String sha256,
        String transferStatus,
        String transferTarget,
        String verifyStatus,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        Long durationMs) {

    public static BackupRecordView of(BackupRecordEntity e) {
        return new BackupRecordView(e.getId(), e.getTriggerType(), e.getBackupType(), e.getStatus(),
                e.getFileName(), e.getSizeBytes(), e.getSha256(), e.getTransferStatus(),
                e.getTransferTarget(), e.getVerifyStatus(), e.getErrorMessage(),
                e.getStartedAt(), e.getFinishedAt(), e.getDurationMs());
    }
}
