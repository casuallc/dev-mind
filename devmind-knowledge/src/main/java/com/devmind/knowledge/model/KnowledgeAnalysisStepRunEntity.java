package com.devmind.knowledge.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

/**
 * CAP-119 FR-11/FR-12 分析任务步骤快照：选链固化时从模板版本复制插件、配置、超时与重试，
 * 后续模板升级不影响已提交任务。FR-12 由编排器逐步更新状态、尝试次数、输入指纹与产物指针。
 */
@Entity
@Table(name = "knowledge_analysis_step_run",
        indexes = {
                @Index(name = "ix_knowledge_step_run_run", columnList = "run_id"),
                @Index(name = "ix_knowledge_step_run_fingerprint", columnList = "input_fingerprint")
        })
public class KnowledgeAnalysisStepRunEntity {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    @Id
    @Column(length = 32)
    private String id;

    @Column(name = "run_id", length = 32, nullable = false)
    private String runId;

    @Column(name = "step_key", length = 64, nullable = false)
    private String stepKey;

    @Column(length = 200)
    private String name;

    @Column(name = "step_order", nullable = false)
    private int stepOrder;

    @Column(name = "plugin_id", length = 128, nullable = false)
    private String pluginId;

    @Column(name = "plugin_version", length = 32, nullable = false)
    private String pluginVersion;

    @Column(name = "plugin_type", length = 16)
    private String pluginType;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "config_json", length = 16_777_216)
    private String configJson;

    @Column(nullable = false)
    private boolean required = true;

    @Column(name = "timeout_seconds", nullable = false)
    private int timeoutSeconds = 300;

    @Column(name = "max_attempts", nullable = false)
    private int maxAttempts = 1;

    @Column(name = "ai_route", length = 16)
    private String aiRoute;

    @Column(name = "model_endpoint_id")
    private Long modelEndpointId;

    /** FR-13 实际调用的模型端点（成功 AI 步骤记录；结构化步骤为空）。 */
    @Column(name = "ai_endpoint_id")
    private Long aiEndpointId;

    /** FR-13 实际调用的模型名（端点快照的模型；可能随端点配置变化）。 */
    @Column(name = "ai_model", length = 200)
    private String aiModel;

    /** FR-13 调用参数快照 JSON：温度、输入预算、章节选择、Token 用量等。 */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "ai_params_json", length = 16_777_216)
    private String aiParamsJson;

    /** FR-17 Runner 后端执行痕迹：one-shot 会话 ID（模型直连/结构化步骤为空）。 */
    @Column(name = "ai_session_id", length = 64)
    private String aiSessionId;

    @Column(name = "input_fingerprint", length = 64)
    private String inputFingerprint;

    /**
     * FR-18 输入指纹分项输入（JSON）：资料修订/内容摘要、授权范围与敏感级、插件与提示词版本、
     * 模板版本、步骤配置、AI 端点/模型、基础解析与上游产物哈希。用于对比并记录失效原因。
     */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "fingerprint_inputs_json", length = 16_777_216)
    private String fingerprintInputsJson;

    /**
     * FR-18 失效原因：输入指纹与上一次执行不一致（权限、配置、版本或上游产物变化）导致重新执行时
     * 记录；首次执行/复用为空。
     */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "invalidated_reason", length = 16_777_216)
    private String invalidatedReason;

    /** FR-18 跨任务复用的来源步骤（本次未执行、直接复用此前成功产物时记录）。 */
    @Column(name = "reuse_source_step_run_id", length = 32)
    private String reuseSourceStepRunId;

    /**
     * FR-18 成功步骤按输出类型保存的产物（JSON），供下游指纹计算与跨任务复用使用；
     * 与 artifact 正文一致但保留插件给出的类型映射，避免复用端重建产生歧义。
     */
    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(name = "outputs_json", length = 16_777_216)
    private String outputsJson;

    /** 成功步骤产物 FK（knowledge_artifact）；未成功为空。 */
    @Column(name = "artifact_id", length = 32)
    private String artifactId;

    @Column(length = 16, nullable = false)
    private String status = STATUS_PENDING;

    @Column(nullable = false)
    private int attempts;

    @Lob
    @JdbcTypeCode(SqlTypes.LONGVARCHAR)
    @Column(length = 16_777_216)
    private String error;

    private Instant startedAt;
    private Instant finishedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getStepKey() { return stepKey; }
    public void setStepKey(String stepKey) { this.stepKey = stepKey; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public int getStepOrder() { return stepOrder; }
    public void setStepOrder(int stepOrder) { this.stepOrder = stepOrder; }
    public String getPluginId() { return pluginId; }
    public void setPluginId(String pluginId) { this.pluginId = pluginId; }
    public String getPluginVersion() { return pluginVersion; }
    public void setPluginVersion(String pluginVersion) { this.pluginVersion = pluginVersion; }
    public String getPluginType() { return pluginType; }
    public void setPluginType(String pluginType) { this.pluginType = pluginType; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getMaxAttempts() { return maxAttempts; }
    public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
    public String getAiRoute() { return aiRoute; }
    public void setAiRoute(String aiRoute) { this.aiRoute = aiRoute; }
    public Long getModelEndpointId() { return modelEndpointId; }
    public void setModelEndpointId(Long modelEndpointId) { this.modelEndpointId = modelEndpointId; }
    public Long getAiEndpointId() { return aiEndpointId; }
    public void setAiEndpointId(Long aiEndpointId) { this.aiEndpointId = aiEndpointId; }
    public String getAiModel() { return aiModel; }
    public void setAiModel(String aiModel) { this.aiModel = aiModel; }
    public String getAiParamsJson() { return aiParamsJson; }
    public void setAiParamsJson(String aiParamsJson) { this.aiParamsJson = aiParamsJson; }
    public String getAiSessionId() { return aiSessionId; }
    public void setAiSessionId(String aiSessionId) { this.aiSessionId = aiSessionId; }
    public String getInputFingerprint() { return inputFingerprint; }
    public void setInputFingerprint(String inputFingerprint) { this.inputFingerprint = inputFingerprint; }
    public String getFingerprintInputsJson() { return fingerprintInputsJson; }
    public void setFingerprintInputsJson(String fingerprintInputsJson) {
        this.fingerprintInputsJson = fingerprintInputsJson;
    }
    public String getInvalidatedReason() { return invalidatedReason; }
    public void setInvalidatedReason(String invalidatedReason) {
        this.invalidatedReason = invalidatedReason;
    }
    public String getReuseSourceStepRunId() { return reuseSourceStepRunId; }
    public void setReuseSourceStepRunId(String reuseSourceStepRunId) {
        this.reuseSourceStepRunId = reuseSourceStepRunId;
    }
    public String getOutputsJson() { return outputsJson; }
    public void setOutputsJson(String outputsJson) { this.outputsJson = outputsJson; }
    public String getArtifactId() { return artifactId; }
    public void setArtifactId(String artifactId) { this.artifactId = artifactId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public int getAttempts() { return attempts; }
    public void setAttempts(int attempts) { this.attempts = attempts; }
    public String getError() { return error; }
    public void setError(String error) { this.error = error; }
    public Instant getStartedAt() { return startedAt; }
    public void setStartedAt(Instant startedAt) { this.startedAt = startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public void setFinishedAt(Instant finishedAt) { this.finishedAt = finishedAt; }
}
