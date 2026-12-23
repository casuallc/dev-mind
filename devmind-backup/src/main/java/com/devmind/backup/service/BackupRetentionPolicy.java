package com.devmind.backup.service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

/**
 * CAP-125 FR-06：备份文件命名与保留策略——纯函数，单测直接驱动（日留存边界/月度归档
 * 豁免/跨月跨年）。
 *
 * <p>文件命名：日常备份 {@code devmind-<yyyyMMdd-HHmmss>.dump}；每月首个成功备份标记为
 * 月度归档，文件名插入 {@code -monthly}（{@code devmind-<ts>-monthly.dump}）。远端清理
 * 只碰 {@code devmind-*.dump} 前缀文件，月度归档按 archiveMonths 豁免（防误删他人文件）。</p>
 */
public final class BackupRetentionPolicy {

    public static final String FILE_PREFIX = "devmind-";
    public static final String FILE_SUFFIX = ".dump";
    public static final String ARCHIVE_TAG = "-monthly";

    private static final DateTimeFormatter TS_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private BackupRetentionPolicy() {
    }

    /** 日常备份文件名。 */
    public static String newFileName(Instant at) {
        return FILE_PREFIX + TS_FORMAT.format(LocalDateTime.ofInstant(at, ZoneId.systemDefault())) + FILE_SUFFIX;
    }

    /** 转月度归档文件名（devmind-20261201-030000.dump → devmind-20261201-030000-monthly.dump）。 */
    public static String toArchiveName(String fileName) {
        if (fileName == null || !fileName.endsWith(FILE_SUFFIX) || fileName.contains(ARCHIVE_TAG)) {
            return fileName;
        }
        return fileName.substring(0, fileName.length() - FILE_SUFFIX.length()) + ARCHIVE_TAG + FILE_SUFFIX;
    }

    /** 是否平台自管备份文件（远端清理前缀约束：只删自己产物，防误删他人文件）。 */
    public static boolean isManagedFile(String fileName) {
        return fileName != null && fileName.startsWith(FILE_PREFIX) && fileName.endsWith(FILE_SUFFIX);
    }

    /** 是否月度归档文件。 */
    public static boolean isArchiveFile(String fileName) {
        return isManagedFile(fileName) && fileName.contains(ARCHIVE_TAG);
    }

    /** 从文件名解析备份时间（非自管文件/格式不符返回 null）。 */
    public static LocalDateTime parseTimestamp(String fileName) {
        if (!isManagedFile(fileName)) {
            return null;
        }
        String core = fileName.substring(FILE_PREFIX.length(), fileName.length() - FILE_SUFFIX.length());
        if (core.endsWith(ARCHIVE_TAG)) {
            core = core.substring(0, core.length() - ARCHIVE_TAG.length());
        }
        try {
            return LocalDateTime.parse(core, TS_FORMAT);
        } catch (Exception e) {
            return null;
        }
    }

    /** 日常备份是否超龄（超过 retentionDays 天）。 */
    public static boolean isDailyExpired(LocalDateTime backupAt, LocalDateTime now, int retentionDays) {
        return backupAt.isBefore(now.minus(retentionDays, ChronoUnit.DAYS));
    }

    /** 月度归档是否超龄（超过 archiveMonths 个月；跨月跨年按 YearMonth 口径）。 */
    public static boolean isArchiveExpired(LocalDateTime backupAt, LocalDateTime now, int archiveMonths) {
        YearMonth backupMonth = YearMonth.from(backupAt);
        YearMonth cutoff = YearMonth.from(now).minusMonths(archiveMonths);
        return backupMonth.isBefore(cutoff);
    }

    /**
     * 文件名级过期判定（远端清理用，只能看到文件名）：非自管文件永不删；
     * 月度归档按 archiveMonths 豁免，日常按 retentionDays。
     */
    public static boolean isExpiredFile(String fileName, LocalDateTime now, int retentionDays, int archiveMonths) {
        LocalDateTime ts = parseTimestamp(fileName);
        if (ts == null) {
            return false; // 解析不出时间的自管文件不删（宁留不错删）
        }
        if (isArchiveFile(fileName)) {
            return isArchiveExpired(ts, now, archiveMonths);
        }
        return isDailyExpired(ts, now, retentionDays);
    }
}
