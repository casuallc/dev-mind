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
        indexes = @Index(name = "ix_knowledge_step_run_run", columnList = "run_id"))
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
