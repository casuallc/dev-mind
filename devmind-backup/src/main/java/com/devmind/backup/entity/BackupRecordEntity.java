package com.devmind.backup.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * backup_record 表（CAP-125）：每次备份执行记录（定时/手动），状态机
 * RUNNING → SUCCESS / FAILED / VERIFY_FAILED；传输状态独立字段（传输失败不回滚备份本体）。
 *
 * <p>长文本 errorMessage 用 @JdbcTypeCode(SqlTypes.LONGVARCHAR)（禁裸 @Lob，防 PG oid 事故）；
 * 字符串默认值 @ColumnDefault 必带引号（H2 红线）。</p>
 */
@Entity
@Table(name = "backup_record")
public class BackupRecordEntity {

    // ---- trigger_type ----
    public static final String TRIGGER_SCHEDULED = "SCHEDULED";
    public static final String TRIGGER_MANUAL = "MANUAL";

    // ---- backup_type ----
    public static final String TYPE_DAILY = "DAILY";
    public static final String TYPE_MONTHLY_ARCHIVE = "MONTHLY_ARCHIVE";

    // ---- status ----
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_FAILED = "FAILED";
    /** dump 产物校验（大小/sha256/pg_restore --list/深校验）未过 */
    public static final String STATUS_VERIFY_FAILED = "VERIFY_FAILED";

    // ---- transfer_status ----
    /** 未配置传输目标 */
    public static final String TRANSFER_NONE = "NONE";
    public static final String TRANSFER_PENDING = "PENDING";
    public static final String TRANSFER_OK = "OK";
    public static final String TRANSFER_FAILED = "FAILED";

    // ---- verify_status ----
    public static final String VERIFY_OK = "OK";
    public static final String VERIFY_FAILED = "FAILED";
    public static final String VERIFY_SKIPPED = "SKIPPED";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "trigger_type", length = 16)
    private String triggerType;

    @ColumnDefault("'DAILY'")
    @Column(name = "backup_type", length = 20)
    private String backupType = TYPE_DAILY;

    @Column(name = "status", length = 20)
    private String status;

    /** 产物文件名（devmind-&lt;yyyyMMdd-HHmmss&gt;.dump，月度归档带 -monthly） */
    @Column(name = "file_name", length = 255)
    private String fileName;

    /** 产物本地完整路径（服务器路径，不含密钥类信息） */
    @Column(name = "file_path", length = 1024)
    private String filePath;

    @Column(name = "size_bytes")
    private Long sizeBytes;

    @Column(name = "sha256", length = 64)
    private String sha256;

    @ColumnDefault("'NONE'")
    @Column(name = "transfer_status", length = 16)
    private String transferStatus = TRANSFER_NONE;

    /** 实际落地目标描述（如 /mnt/nas/backups 或 user@host:/dir），不回显密钥 */
    @Column(name = "transfer_target", length = 512)
    private String transferTarget;

    @Column(name = "verify_status", length = 16)
    private String verifyStatus;

    /** 失败原因（pg_dump/pg_restore stderr 尾巴，截断 2KB） */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "error_message", length = 16_777_216)
    private String errorMessage;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "duration_ms")
    private Long durationMs;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getTriggerType() {
        return triggerType;
    }

    public void setTriggerType(String triggerType) {
        this.triggerType = triggerType;
    }

    public String getBackupType() {
        return backupType;
    }

    public void setBackupType(String backupType) {
        this.backupType = backupType;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getFileName() {
        return fileName;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public String getFilePath() {
        return filePath;
    }

    public void setFilePath(String filePath) {
        this.filePath = filePath;
    }

    public Long getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(Long sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public String getSha256() {
        return sha256;
    }

    public void setSha256(String sha256) {
        this.sha256 = sha256;
    }

    public String getTransferStatus() {
        return transferStatus;
    }

    public void setTransferStatus(String transferStatus) {
        this.transferStatus = transferStatus;
    }

    public String getTransferTarget() {
        return transferTarget;
    }

    public void setTransferTarget(String transferTarget) {
        this.transferTarget = transferTarget;
    }

    public String getVerifyStatus() {
        return verifyStatus;
    }

    public void setVerifyStatus(String verifyStatus) {
        this.verifyStatus = verifyStatus;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Long getDurationMs() {
        return durationMs;
    }

    public void setDurationMs(Long durationMs) {
        this.durationMs = durationMs;
    }
}
