package com.devmind.security.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * vuln_intel_sync_settings 表（CAP-66 FR-10-6）：漏洞情报同步的界面开关——平台级单行配置（id 固定 1）。
 *
 * <p>无配置行 = 沿用 {@code devmind.security.intel-enabled} 的配置默认值（默认开启），
 * 不落库；界面第一次「停止/开启」才建行，之后重启仍保持界面最后一次设置。</p>
 *
 * <p>存的是<b>界面开关值</b>而非「是否最终生效」：生效 = 配置文件硬开关 AND 本行开关，
 * 这样离线环境（配置 {@code intel-enabled=false}）不会被界面误打开。Boolean 列可空 +
 * Service 层默认值兜底（Boolean 列禁 @ColumnDefault，同 CAP-114 workspace_cleanup_config 惯例）。</p>
 */
@Entity
@Table(name = "vuln_intel_sync_settings")
public class VulnIntelSyncSettingsEntity {

    /** 单行配置固定主键 */
    public static final long SINGLETON_ID = 1L;

    @Id
    private Long id = SINGLETON_ID;

    /** 界面开关（null = 无显式设置，按默认值 true 处理） */
    @Column(name = "enabled")
    private Boolean enabled;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
}
