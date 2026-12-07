package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;

/** CAP-119 FR-01/§7：资料级授权，主体为 USER/DEPT/ROLE/PROJECT。 */
@Entity
@Table(name = "knowledge_material_grant",
        uniqueConstraints = @UniqueConstraint(name = "uk_knowledge_material_grant",
                columnNames = {"material_id", "subject_type", "subject_id", "permission_code"}))
public class KnowledgeMaterialGrantEntity {

    public static final String SUBJECT_USER = "USER";
    public static final String SUBJECT_DEPT = "DEPT";
    public static final String SUBJECT_ROLE = "ROLE";
    public static final String SUBJECT_PROJECT = "PROJECT";
    public static final String PERMISSION_READ = "READ";
    public static final String PERMISSION_REVIEW = "REVIEW";
    public static final String PERMISSION_MANAGE = "MANAGE";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "material_id", length = 32, nullable = false)
    private String materialId;

    @Column(name = "subject_type", length = 16, nullable = false)
    private String subjectType;

    @Column(name = "subject_id", length = 128, nullable = false)
    private String subjectId;

    @Column(name = "permission_code", length = 16, nullable = false)
    private String permission;

    @Column(name = "granted_by", length = 64)
    private String grantedBy;

    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getMaterialId() { return materialId; }
    public void setMaterialId(String materialId) { this.materialId = materialId; }
    public String getSubjectType() { return subjectType; }
    public void setSubjectType(String subjectType) { this.subjectType = subjectType; }
    public String getSubjectId() { return subjectId; }
    public void setSubjectId(String subjectId) { this.subjectId = subjectId; }
    public String getPermission() { return permission; }
    public void setPermission(String permission) { this.permission = permission; }
    public String getGrantedBy() { return grantedBy; }
    public void setGrantedBy(String grantedBy) { this.grantedBy = grantedBy; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
