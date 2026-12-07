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

    /** 配置快照（JSON，secret 字段为 enc1: 密文）；M0 手工来源为空对象。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String configJson;

    /** 配置版本：任何影响采集范围/身份的变更 +1；游标处理由变更时显式指定。 */
    @Column(name = "config_version")
    private Integer configVersion = 1;

    /** 触发方式：MANUAL 手动 / SCHEDULED 由 devmind-task 周期任务触发（payload 带 sourceInstanceId）。 */
    @Column(name = "trigger_mode", length = 16, nullable = false)
    private String triggerMode = TRIGGER_MANUAL;

    /** 同步游标（列名避开 H2 保留字 CURSOR）；空 = 未开始采集。 */
    @Column(name = "sync_cursor", length = 1024)
    private String syncCursor;

    /** 分类映射 JSON：{businessDomains:[], contentTypes:[], valueSource:"SUGGESTED"}，采集条目缺省时套用。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "mapping_json", length = 16_777_216)
    private String mappingJson;

    /** 采集资料缺省访问模式（PRIVATE/PROJECT）；空 = PRIVATE。 */
    @Column(name = "default_access_mode", length = 16)
    private String defaultAccessMode;

    /** 采集资料缺省敏感级；空 = 网关缺省（RESTRICTED）。 */
    @Column(name = "default_sensitivity", length = 16)
    private String defaultSensitivity;

    /** defaultAccessMode=PROJECT 时的项目 FK。 */
    @Column(name = "project_id", length = 32)
    private String projectId;

    @Column(length = 64)
    private String maintainer;

    private Instant createdAt;
    private Instant updatedAt;

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_DISABLED = "DISABLED";
    public static final String TRIGGER_MANUAL = "MANUAL";
    public static final String TRIGGER_SCHEDULED = "SCHEDULED";
    public static final String TRIGGER_RETRY = "RETRY";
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
    /** 存量行可能为 NULL（ddl-auto 不补默认值），读取一律走 getter 兜底。 */
    public Integer getConfigVersion() { return configVersion == null ? 1 : configVersion; }
    public void setConfigVersion(Integer configVersion) { this.configVersion = configVersion; }
    public String getTriggerMode() { return triggerMode == null ? TRIGGER_MANUAL : triggerMode; }
    public void setTriggerMode(String triggerMode) { this.triggerMode = triggerMode; }
    public String getSyncCursor() { return syncCursor; }
    public void setSyncCursor(String syncCursor) { this.syncCursor = syncCursor; }
    public String getMappingJson() { return mappingJson; }
    public void setMappingJson(String mappingJson) { this.mappingJson = mappingJson; }
    public String getDefaultAccessMode() { return defaultAccessMode; }
    public void setDefaultAccessMode(String defaultAccessMode) { this.defaultAccessMode = defaultAccessMode; }
    public String getDefaultSensitivity() { return defaultSensitivity; }
    public void setDefaultSensitivity(String defaultSensitivity) { this.defaultSensitivity = defaultSensitivity; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String projectId) { this.projectId = projectId; }
    public String getMaintainer() { return maintainer; }
    public void setMaintainer(String maintainer) { this.maintainer = maintainer; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
