package com.devmind.backup.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-06：保留策略纯函数——文件命名/解析、日留存边界、月度归档豁免、跨月跨年。
 */
class BackupRetentionPolicyTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 23, 10, 0);

    @Test
    void fileNameRoundTrip() {
        String name = BackupRetentionPolicy.newFileName(Instant.parse("2026-12-23T02:30:00Z"));
        assertTrue(BackupRetentionPolicy.isManagedFile(name));
        assertEquals(name, "devmind-" + name.substring(8, 23) + ".dump");
        LocalDateTime ts = BackupRetentionPolicy.parseTimestamp(name);
        assertEquals(2026, ts.getYear());
    }

    @Test
    void archiveName() {
        assertEquals("devmind-20261201-030000-monthly.dump",
                BackupRetentionPolicy.toArchiveName("devmind-20261201-030000.dump"));
        // 幂等：已是归档名不重复追加
        assertEquals("devmind-20261201-030000-monthly.dump",
                BackupRetentionPolicy.toArchiveName("devmind-20261201-030000-monthly.dump"));
        assertTrue(BackupRetentionPolicy.isArchiveFile("devmind-20261201-030000-monthly.dump"));
        assertFalse(BackupRetentionPolicy.isArchiveFile("devmind-20261201-030000.dump"));
    }

    @Test
    void managedFilePrefixConstraint() {
        assertTrue(BackupRetentionPolicy.isManagedFile("devmind-20261201-030000.dump"));
        // 他人文件/非自管前缀永不命中（远端清理防误删）
        assertFalse(BackupRetentionPolicy.isManagedFile("other-20261201.dump"));
        assertFalse(BackupRetentionPolicy.isManagedFile("devmind-notes.txt"));
        assertFalse(BackupRetentionPolicy.isManagedFile("devmind-20261201-030000.sql"));
        assertFalse(BackupRetentionPolicy.isManagedFile(null));
    }

    @Test
    void dailyRetentionBoundary() {
        LocalDateTime backupAt = LocalDateTime.of(2026, 12, 9, 10, 0); // 恰好 14 天前
        // 14 天整未超龄（isBefore 口径），再早 1 秒超龄
        assertFalse(BackupRetentionPolicy.isDailyExpired(backupAt, NOW, 14));
        assertTrue(BackupRetentionPolicy.isDailyExpired(backupAt.minusSeconds(1), NOW, 14));
        assertFalse(BackupRetentionPolicy.isDailyExpired(backupAt.plusDays(1), NOW, 14));
    }

    @Test
    void archiveExemptionAndExpiry() {
        // 归档不按日留存清理：30 天前的归档在 retentionDays=14 下仍保留
        String archive = "devmind-20261123-030000-monthly.dump";
        assertFalse(BackupRetentionPolicy.isExpiredFile(archive, NOW, 14, 6));
        // 日常备份 30 天前 → 超龄
        assertTrue(BackupRetentionPolicy.isExpiredFile("devmind-20261123-030000.dump", NOW, 14, 6));
        // 归档超 archiveMonths=6：2026-05 的归档在 2026-12（cutoff=2026-06）已超龄
        assertTrue(BackupRetentionPolicy.isExpiredFile("devmind-20260501-030000-monthly.dump", NOW, 14, 6));
        // 2026-06 的归档恰好等于 cutoff，保留
        assertFalse(BackupRetentionPolicy.isExpiredFile("devmind-20260601-030000-monthly.dump", NOW, 14, 6));
    }

    @Test
    void archiveExpiryAcrossYear() {
        // 跨年：2025-12 的归档在 2026-06（cutoff=2025-12）恰好保留，2025-11 超龄
        LocalDateTime june = LocalDateTime.of(2026, 6, 15, 3, 0);
        assertFalse(BackupRetentionPolicy.isArchiveExpired(
                LocalDateTime.of(2025, 12, 1, 3, 0), june, 6));
        assertTrue(BackupRetentionPolicy.isArchiveExpired(
                LocalDateTime.of(2025, 11, 1, 3, 0), june, 6));
        // archiveMonths=0（不做归档）：cutoff=当月，历史月份归档全部超龄清理，当月不归零误清
        assertTrue(BackupRetentionPolicy.isArchiveExpired(
                LocalDateTime.of(2026, 5, 1, 3, 0), june, 0));
        assertFalse(BackupRetentionPolicy.isArchiveExpired(
                LocalDateTime.of(2026, 6, 1, 3, 0), june, 0));
    }

    @Test
    void unparseableManagedFileNeverDeleted() {
        // 自管前缀但时间戳解析不出 → 宁留不错删
        assertFalse(BackupRetentionPolicy.isExpiredFile("devmind-manual-backup.dump", NOW, 14, 6));
        assertNull(BackupRetentionPolicy.parseTimestamp("devmind-manual-backup.dump"));
    }
}
