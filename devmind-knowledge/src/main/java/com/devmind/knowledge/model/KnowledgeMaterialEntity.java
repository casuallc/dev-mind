package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/**
 * CAP-119：资料身份 = 来源实例 + 原记录 ID；修订历史见 {@link KnowledgeMaterialRevisionEntity}。
 * 访问模式只有 PRIVATE（仅授权主体）与 PROJECT（项目可见性交集）；缺省按最严处理。
 */
@Entity
@Table(name = "knowledge_material",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_material_source_record",
                columnNames = {"source_instance_id", "source_record_id"}))
public class KnowledgeMaterialEntity {

    public static final String ACCESS_PRIVATE = "PRIVATE";
    public static final String ACCESS_PROJECT = "PROJECT";
    public static final String SENSITIVITY_RESTRICTED = "RESTRICTED";
    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_ARCHIVED = "ARCHIVED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "source_instance_id", length = 32, nullable = false)
    private String sourceInstanceId;

    @Column(name = "source_record_id", length = 128, nullable = false)
    private String sourceRecordId;

    @Column(length = 64)
    private String maintainer;

    @Column(name = "access_mode", length = 16, nullable = false)
    private String accessMode = ACCESS_PRIVATE;

    @Column(length = 16, nullable = false)
    private String sensitivity = SENSITIVITY_RESTRICTED;

    @Column(name = "project_id", length = 64)
    private String projectId;

    @Column(length = 16, nullable = false)
    private String status = STATUS_ACTIVE;

    private Instant createdAt;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getSourceInstanceId() { return sourceInstanceId; }
    public void setSourceInstanceId(String sourceInstanceId) { this.sourceInstanceId = sourceInstanceId; }
    public String getSourceRecordId() { return sourceRecordId; }
    public void setSourceRecordId(String sourceRecordId) { this.sourceRecordId = sourceRecordId; }
    public String getMaintainer() { return maintainer; }
    public void setMaintainer(String maintainer) { this.maintainer = maintainer; }
    public String getAccessMode() { return accessMode; }
    public void setAccessMode(String accessMode) { this.accessMode = accessMode; }
    public String getSensitivity() { return sensitivity; }
    public void setSensitivity(String sensitivity) { this.sensitivity = sensitivity; }
    public String getProjectId() { return projectId; }
    public void setProjectId(String projectId) { this.projectId = projectId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
}
