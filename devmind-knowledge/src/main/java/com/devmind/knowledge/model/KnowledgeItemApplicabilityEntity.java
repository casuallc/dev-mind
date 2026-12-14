package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * CAP-119 FR-04/FR-05：条目修订的适用性规范化明细。每个维度一行，操作符区分
 * 精确值、集合、范围、全部与未知；未知不等于通用。
 */
@Entity
@Table(name = "knowledge_item_applicability")
public class KnowledgeItemApplicabilityEntity {

    public static final String OP_EQ = "EQ";
    public static final String OP_IN = "IN";
    public static final String OP_RANGE = "RANGE";
    public static final String OP_ALL = "ALL";
    public static final String OP_UNKNOWN = "UNKNOWN";

    /** 平台已建模的适用性维度全集（唯一权威来源，KnowledgeItemService 校验与 AI 插件过滤共用）。 */
    public static final java.util.Set<String> KNOWN_DIMENSIONS = java.util.Set.of(
            "PRODUCT", "VERSION", "OS", "ARCH", "DEPLOY", "PROJECT", "ENV",
            "SOURCE_VERSION", "TARGET_VERSION", "TEST_CONDITION", "SPEC", "LICENSE",
            "AUDIENCE", "DEPENDENCY");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "item_revision_id", length = 32, nullable = false)
    private String itemRevisionId;

    @Column(length = 32, nullable = false)
    private String dimension;

    @Column(name = "operator_code", length = 8, nullable = false)
    private String operator;

    @Column(name = "value_text", length = 1000)
    private String value;

    @Column(name = "start_value", length = 255)
    private String startValue;

    @Column(name = "end_value", length = 255)
    private String endValue;

    @Column(length = 32)
    private String unit;

    /** 该维度结论所依据的条目证据（可空）。 */
    @Column(name = "evidence_id")
    private Long evidenceId;

    @Column(nullable = false)
    private boolean confirmed;

    @Column(name = "confirmed_by", length = 64)
    private String confirmedBy;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getItemRevisionId() { return itemRevisionId; }
    public void setItemRevisionId(String itemRevisionId) { this.itemRevisionId = itemRevisionId; }
    public String getDimension() { return dimension; }
    public void setDimension(String dimension) { this.dimension = dimension; }
    public String getOperator() { return operator; }
    public void setOperator(String operator) { this.operator = operator; }
    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }
    public String getStartValue() { return startValue; }
    public void setStartValue(String startValue) { this.startValue = startValue; }
    public String getEndValue() { return endValue; }
    public void setEndValue(String endValue) { this.endValue = endValue; }
    public String getUnit() { return unit; }
    public void setUnit(String unit) { this.unit = unit; }
    public Long getEvidenceId() { return evidenceId; }
    public void setEvidenceId(Long evidenceId) { this.evidenceId = evidenceId; }
    public boolean isConfirmed() { return confirmed; }
    public void setConfirmed(boolean confirmed) { this.confirmed = confirmed; }
    public String getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(String confirmedBy) { this.confirmedBy = confirmedBy; }
    public Instant getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(Instant confirmedAt) { this.confirmedAt = confirmedAt; }
}
