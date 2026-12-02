package com.devmind.model;

import com.devmind.common.model.ModelEndpointView;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * CAP-48 FR-01 模型端点（一等平台资源）：一个可调用的模型服务实例。
 *
 * <p>凭据以 {@code enc1:} AES-GCM 密文落 {@code api_key_enc}，任何视图不回显明文。
 * {@code model} 的语义按 kind 走：对话端点是 OpenAI 兼容服务的模型名；
 * {@code DECISION} 端点是 laya 的 checkpoint 别名（english / multilingual / typed-decisions），
 * 可空 = 由边车按语言自动路由。</p>
 *
 * <p>CAP-116 起 {@code EMBEDDING} 类型下线（知识库去向量化）：不可新建、不可设默认，
 * 存量记录保留展示并标注「已停用」。{@code dimensions}/{@code batchSize}/{@code topK}/
 * {@code threshold} 只对存量 EMBEDDING 记录有意义（历史值保留），CHAT 与 DECISION 端点一律留空。</p>
 *
 * <p>红线：{@code is_default}/{@code last_test_ok} 是布尔列 → <b>禁 @ColumnDefault</b>
 * （MySQL bit 列不接受 default 'false' 建列），靠实体初始值 + getter 兜底。</p>
 */
@Entity
@Table(name = "model_endpoints")
public class ModelEndpointEntity {

    /** kind 合同值引自 SPI 视图（跨模块只许一份定义；RERANK 尚无消费方，留在本侧；EMBEDDING 为 CAP-116 存量识别用） */
    public static final String KIND_EMBEDDING = ModelEndpointView.KIND_EMBEDDING;
    public static final String KIND_CHAT = ModelEndpointView.KIND_CHAT;
    public static final String KIND_DECISION = ModelEndpointView.KIND_DECISION;
    public static final String KIND_RERANK = "RERANK";

    public static final String PROVIDER_OPENAI = "openai-compatible";
    public static final String PROVIDER_LAYA = ModelEndpointView.PROVIDER_LAYA;
    public static final String PROVIDER_MOCK = "mock";

    public static final String STATUS_ACTIVE = "active";
    public static final String STATUS_DISABLED = "disabled";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** CHAT（通用对话）/ DECISION（CAP-55 决策）；EMBEDDING 自 CAP-116 下线（存量保留）；RERANK 预留，传值 400 */
    @Column(nullable = false, length = 16)
    private String kind = KIND_CHAT;

    @Column(nullable = false, length = 128)
    private String name;

    /** openai-compatible（CHAT）| laya（DECISION，laya 决策边车）| mock */
    @Column(nullable = false, length = 32)
    private String provider = PROVIDER_OPENAI;

    /** OpenAI 兼容服务根地址（如 https://api.openai.com/v1）；mock 可空 */
    @Column(name = "base_url", length = 512)
    private String baseUrl;

    /** enc1: 密文（AES-GCM，域 devmind-model）；永不明文回显 */
    @Column(name = "api_key_enc", length = 1024)
    private String apiKeyEnc;

    @Column(length = 128)
    private String model;

    /** 向量维度（仅存量 EMBEDDING 记录的历史值；CAP-116 停写） */
    private Integer dimensions;

    @Column(name = "timeout_seconds", nullable = false)
    private int timeoutSeconds = 30;

    @Column(name = "batch_size", nullable = false)
    private int batchSize = 32;

    /** 检索条数覆盖（仅存量 EMBEDDING 记录的历史值；CAP-116 停写） */
    @Column(name = "top_k")
    private Integer topK;

    /** 余弦阈值覆盖（仅存量 EMBEDDING 记录的历史值；CAP-116 停写） */
    private Double threshold;

    @Column(nullable = false, length = 16)
    private String status = STATUS_ACTIVE;

    @Column(name = "is_default", nullable = false)
    private boolean isDefault = false;

    @Column(name = "last_test_at")
    private Instant lastTestAt;

    /** null = 从未测试过 */
    @Column(name = "last_test_ok")
    private Boolean lastTestOk;

    @Column(name = "last_test_message", length = 1000)
    private String lastTestMessage;

    @Column(name = "created_at")
    private Instant createdAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
    public String getApiKeyEnc() { return apiKeyEnc; }
    public void setApiKeyEnc(String apiKeyEnc) { this.apiKeyEnc = apiKeyEnc; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model; }
    public Integer getDimensions() { return dimensions; }
    public void setDimensions(Integer dimensions) { this.dimensions = dimensions; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getBatchSize() { return batchSize; }
    public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
    public Integer getTopK() { return topK; }
    public void setTopK(Integer topK) { this.topK = topK; }
    public Double getThreshold() { return threshold; }
    public void setThreshold(Double threshold) { this.threshold = threshold; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public boolean isDefault() { return isDefault; }
    public void setDefault(boolean isDefault) { this.isDefault = isDefault; }
    public Instant getLastTestAt() { return lastTestAt; }
    public void setLastTestAt(Instant lastTestAt) { this.lastTestAt = lastTestAt; }
    public Boolean getLastTestOk() { return lastTestOk; }
    public void setLastTestOk(Boolean lastTestOk) { this.lastTestOk = lastTestOk; }
    public String getLastTestMessage() { return lastTestMessage; }
    public void setLastTestMessage(String lastTestMessage) { this.lastTestMessage = lastTestMessage; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }

    public boolean mock() {
        return PROVIDER_MOCK.equalsIgnoreCase(provider);
    }

    public boolean active() {
        return STATUS_ACTIVE.equals(status);
    }
}
