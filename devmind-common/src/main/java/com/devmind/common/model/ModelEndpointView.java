package com.devmind.common.model;

/**
 * CAP-48 模型端点解析视图 —— SPI 内部类型，只在模块间内存传递。
 *
 * <p><b>凭据红线</b>：{@link #apiKey()} 是解密后的明文密钥，因此本类型
 * <b>禁止</b>序列化进任何 HTTP 响应、禁止写日志、禁止进异常消息。
 * HTTP 侧视图只暴露 {@code hasApiKey} 布尔位。与 CAP-18
 * {@code IntegrationConnector.testConnection(cfg, token)} 显式传凭据同口径——
 * 凭据由服务层解密后经 SPI 交给真正的调用方，连接器/客户端不接触持久层。</p>
 *
 * <p>{@code provider} 决定调用方式：{@code openai-compatible} 走 OpenAI 兼容 HTTP 协议；
 * {@code laya} 走决策边车协议；{@code mock} 走内置假应答（测试/E2E 用）。</p>
 *
 * @param id             端点 ID
 * @param kind           CHAT / DECISION（EMBEDDING 自 CAP-116 起下线：存量记录保留展示，
 *                       不可新建；RERANK 仍是预留值）
 * @param provider       openai-compatible（CHAT）| laya（DECISION，见 {@link #PROVIDER_LAYA}）| mock
 * @param name           展示名
 * @param baseUrl        OpenAI 兼容服务根地址（mock 可空）
 * @param apiKey         解密后的密钥（可空；禁外泄）
 * @param model          模型名
 * @param dimensions     向量维度（仅存量 EMBEDDING 记录有意义；CAP-116 起停写）
 * @param timeoutSeconds 单次 HTTP 请求超时
 * @param batchSize      单次请求最大文本条数（仅存量 EMBEDDING 记录有意义）
 * @param topK           检索条数覆盖（仅存量 EMBEDDING 记录有意义）
 * @param threshold      余弦阈值覆盖（仅存量 EMBEDDING 记录有意义）
 */
public record ModelEndpointView(
        long id,
        String kind,
        String provider,
        String name,
        String baseUrl,
        String apiKey,
        String model,
        Integer dimensions,
        int timeoutSeconds,
        int batchSize,
        Integer topK,
        Double threshold) {

    /**
     * 向量端点（CAP-116 起随知识库去向量化下线）：不可新建，常量仅为识别存量记录保留——
     * 端点列表要把它们标注「已停用」。
     */
    public static final String KIND_EMBEDDING = "EMBEDDING";
    /**
     * 通用对话端点（FR-11 起可登记；消费方为 CAP-49 问答模型执行体）。
     * <b>跨模块合同值</b>：实体侧与消费方都比对它，只许在此定义一份。
     */
    public static final String KIND_CHAT = "CHAT";
    /**
     * 决策端点（CAP-55 FR-02；消费方为 {@code DecisionEngine}）。协议是 laya 边车自己的
     * {@code /healthz} + {@code /v1/predict}，<b>不是</b> OpenAI 兼容——所以它的 provider 是
     * {@link #PROVIDER_LAYA} 而不是 {@code openai-compatible}。
     * <b>跨模块合同值</b>：实体侧与消费方都比对它，只许在此定义一份。
     */
    public static final String KIND_DECISION = "DECISION";
    public static final String PROVIDER_OPENAI = "openai-compatible";
    /**
     * laya 决策边车协议（CAP-55 FR-01 的 {@code tools/laya-sidecar}）。仅 {@link #KIND_DECISION} 用它：
     * 决策端点的 baseUrl 只填边车根地址（如 {@code http://host:8377}），<b>不带 /v1</b>。
     */
    public static final String PROVIDER_LAYA = "laya";
    public static final String PROVIDER_MOCK = "mock";

    public boolean mock() {
        return PROVIDER_MOCK.equalsIgnoreCase(provider);
    }

    /**
     * 是否通用对话端点。CAP-49 的模型执行体用本方法过滤——把其它类型端点当对话端点用会拿
     * 错模型名去打 {@code /chat/completions}。
     */
    public boolean chat() {
        return KIND_CHAT.equals(kind);
    }

    /**
     * 是否决策端点。CAP-55 的消费方（{@code HttpDecisionEngine}）用本方法过滤——
     * 把对话端点当决策端点用会拿 OpenAI 兼容地址去打 {@code /v1/predict}。
     */
    public boolean decision() {
        return KIND_DECISION.equals(kind);
    }

    /** 平台默认端点无库级覆盖时的展示名 */
    public String display() {
        return name == null || name.isBlank() ? (model == null ? provider : model) : name;
    }
}
