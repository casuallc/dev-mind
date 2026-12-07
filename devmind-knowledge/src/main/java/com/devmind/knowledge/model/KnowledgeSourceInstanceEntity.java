package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-07：采集来源实例。M0 仅内置手工来源 {@code manual}，M1 起由插件配置多个实例。
 * 凭据引用只存受控引用名，不存明文。
 */
@Entity
@Table(name = "knowledge_source_instance",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_source_plugin_key",
                columnNames = {"plugin_id", "source_key"}))
public class KnowledgeSourceInstanceEntity {

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "plugin_id", length = 64, nullable = false)
    private String pluginId;

    @Column(name = "plugin_version", length = 32, nullable = false)
    private String pluginVersion = "1";

    @Column(name = "source_key", length = 128, nullable = false)
    private String sourceKey;

    @Column(length = 200)
    private String name;

    @Column(length = 16, nullable = false)
    private String status = STATUS_ACTIVE;

    /** 配置快照（JSON）；M0 手工来源为空对象。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String configJson;

    @Column(length = 64)
    private String maintainer;

    private Instant createdAt;
    private Instant updatedAt;

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";
    public static final String MANUAL_ID = "manual";

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getPluginId() { return pluginId; }
    public void setPluginId(String pluginId) { this.pluginId = pluginId; }
    public String getPluginVersion() { return pluginVersion; }
    public void setPluginVersion(String pluginVersion) { this.pluginVersion = pluginVersion; }
    public String getSourceKey() { return sourceKey; }
    public void setSourceKey(String sourceKey) { this.sourceKey = sourceKey; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public String getMaintainer() { return maintainer; }
    public void setMaintainer(String maintainer) { this.maintainer = maintainer; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
