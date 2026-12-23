package com.devmind.backup.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * backup_config 表（CAP-125）：PG 定时备份策略——平台级单行配置（id 固定 1）。
 * 无配置行 = 接口返回默认值不落库，PUT 才建行（同 workspace_cleanup_config 惯例）。
 *
 * <p>Boolean/Integer 列一律可空 + Service 层默认值兜底（Boolean 列禁 @ColumnDefault，
 * 存量表平滑加列）；字符串默认值 @ColumnDefault 必带引号（H2 红线）。</p>
 */
@Entity
@Table(name = "backup_config")
public class BackupConfigEntity {

    /** 单行配置固定主键 */
    public static final long SINGLETON_ID = 1L;

    /** 传输目标：仅本地（默认，M1 行为） */
    public static final String TARGET_NONE = "NONE";
    /** 传输目标：本机挂载的独立磁盘/NAS 目录 */
    public static final String TARGET_LOCAL_DIR = "LOCAL_DIR";
    /** 传输目标：SSH 远端目录（部署机既有 key 认证） */
    public static final String TARGET_SSH = "SSH";

    @Id
    private Long id = SINGLETON_ID;

    /** 总开关（null 按默认 true 处理） */
    @Column(name = "enabled")
    private Boolean enabled;

    /** 每日执行时间（小时，0~23，默认 3；列名避开 H2 保留字 hour） */
    @Column(name = "run_hour")
    private Integer runHour;

    /** 日常备份保留天数（1~365，默认 14） */
    @Column(name = "retention_days")
    private Integer retentionDays;

    /** 月度归档保留月数（0~60，默认 6；0=不做月度归档） */
    @Column(name = "archive_months")
    private Integer archiveMonths;

    /** pg_dump/pg_restore 客户端可执行文件路径（空=PATH 探测） */
    @Column(name = "pg_dump_path", length = 512)
    private String pgDumpPath;

    /** 深校验开关：备份后建临时库实际灌入验证（默认 false，开销大） */
    @Column(name = "verify_restore")
    private Boolean verifyRestore;

    /** 传输目标类型：NONE / LOCAL_DIR / SSH */
    @ColumnDefault("'NONE'")
    @Column(name = "target_type", length = 16)
    private String targetType;

    /** LOCAL_DIR 的本机目录 或 SSH 的远端目录 */
    @Column(name = "target_dir", length = 512)
    private String targetDir;

    /** SSH 目标主机 */
    @Column(name = "ssh_host", length = 255)
    private String sshHost;

    /** SSH 端口（默认 22） */
    @Column(name = "ssh_port")
    private Integer sshPort;

    /** SSH 登录用户（认证用部署机既有 SSH key，不配账号密码） */
    @Column(name = "ssh_user", length = 64)
    private String sshUser;

    /** 上次触发时间（页面展示） */
    @Column(name = "last_run_at")
    private Instant lastRunAt;

    /** 上次成功时间（调度比对：不在今天才触发；超期巡检基准） */
    @Column(name = "last_success_at")
    private Instant lastSuccessAt;

    /** 上次执行报告（JSON 文本，页面展示） */
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "last_report", length = 16_777_216)
    private String lastReport;

    @Column(name = "updated_at")
    private Instant updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public Integer getRunHour() {
        return runHour;
    }

    public void setRunHour(Integer runHour) {
        this.runHour = runHour;
    }

    public Integer getRetentionDays() {
        return retentionDays;
    }

    public void setRetentionDays(Integer retentionDays) {
        this.retentionDays = retentionDays;
    }

    public Integer getArchiveMonths() {
        return archiveMonths;
    }

    public void setArchiveMonths(Integer archiveMonths) {
        this.archiveMonths = archiveMonths;
    }

    public String getPgDumpPath() {
        return pgDumpPath;
    }

    public void setPgDumpPath(String pgDumpPath) {
        this.pgDumpPath = pgDumpPath;
    }

    public Boolean getVerifyRestore() {
        return verifyRestore;
    }

    public void setVerifyRestore(Boolean verifyRestore) {
        this.verifyRestore = verifyRestore;
    }

    public String getTargetType() {
        return targetType;
    }

    public void setTargetType(String targetType) {
        this.targetType = targetType;
    }

    public String getTargetDir() {
        return targetDir;
    }

    public void setTargetDir(String targetDir) {
        this.targetDir = targetDir;
    }

    public String getSshHost() {
        return sshHost;
    }

    public void setSshHost(String sshHost) {
        this.sshHost = sshHost;
    }

    public Integer getSshPort() {
        return sshPort;
    }

    public void setSshPort(Integer sshPort) {
        this.sshPort = sshPort;
    }

    public String getSshUser() {
        return sshUser;
    }

    public void setSshUser(String sshUser) {
        this.sshUser = sshUser;
    }

    public Instant getLastRunAt() {
        return lastRunAt;
    }

    public void setLastRunAt(Instant lastRunAt) {
        this.lastRunAt = lastRunAt;
    }

    public Instant getLastSuccessAt() {
        return lastSuccessAt;
    }

    public void setLastSuccessAt(Instant lastSuccessAt) {
        this.lastSuccessAt = lastSuccessAt;
    }

    public String getLastReport() {
        return lastReport;
    }

    public void setLastReport(String lastReport) {
        this.lastReport = lastReport;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
