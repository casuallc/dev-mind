package com.devmind.knowledge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * CAP-119 devmind.knowledge.*：解析与正文读取上限。主类 @ConfigurationPropertiesScan 全局扫描。
 */
@ConfigurationProperties(prefix = "devmind.knowledge")
public class KnowledgeProperties {

    /** 手工提交文本/文件正文上限（MB）；文件还受附件单件上限约束。 */
    private int maxContentMb = 20;
    /** PDF 解析页数上限，超出标记 PARTIAL。 */
    private int maxPdfPages = 500;
    /** PPTX 页数上限。 */
    private int maxSlides = 300;
    /** XLSX 工作表数上限。 */
    private int maxSheets = 50;
    /** XLSX 单元格总数上限。 */
    private int maxCells = 200_000;
    /** 章节读取单次返回字符上限；超出按分页返回不截断。 */
    private int maxSectionChars = 20_000;
    /** 检索结果单页上限。 */
    private int maxSearchSize = 100;
    /** FR-07 来源凭据加密密钥（base64 或原始串）；空 = 走 data/auth.key → 自动生成文件链。 */
    private String cryptoKey;
    /** 范围预览单次条目上限。 */
    private int previewLimit = 50;
    /** 单次 collect 拉取批量上限。 */
    private int collectBatchSize = 200;
    /** FR-19 批量分析单批次条目上限（按资料/修订计）。 */
    private int analysisBatchMaxItems = 50;
    /** FR-19 批量分析默认并发数（发起时可覆盖）。 */
    private int analysisBatchDefaultConcurrency = 2;
    /** FR-19 批量分析允许的最大并发数。 */
    private int analysisBatchMaxConcurrency = 8;

    // ---------------- CAP-122 知识问答 ----------------

    /** 问答 AI 路由：RUNNER（默认，one-shot 只读）或 MODEL（默认 CHAT 端点）。 */
    private String qaRoute = "RUNNER";
    /** 问答单轮输入 Token 预算（CJK 感知粗估）；超预算该条失败不截断。 */
    private int qaMaxInputTokens = 12_000;
    /** 问答 AI 调用超时秒数。 */
    private int qaTimeoutSeconds = 300;
    /** 每轮注入的已发布知识上限。 */
    private int qaTopN = 5;
    /** 注入 prompt 的近期历史消息数（超出先丢最老历史）。 */
    private int qaHistoryMessages = 10;
    /** 单会话消息数上限（防刷）。 */
    private int qaMaxMessagesPerSession = 200;
    /** 单条消息字符上限。 */
    private int qaMaxMessageChars = 4_000;

    public int getMaxContentMb() { return maxContentMb; }
    public void setMaxContentMb(int maxContentMb) { this.maxContentMb = maxContentMb; }
    public int getMaxPdfPages() { return maxPdfPages; }
    public void setMaxPdfPages(int maxPdfPages) { this.maxPdfPages = maxPdfPages; }
    public int getMaxSlides() { return maxSlides; }
    public void setMaxSlides(int maxSlides) { this.maxSlides = maxSlides; }
    public int getMaxSheets() { return maxSheets; }
    public void setMaxSheets(int maxSheets) { this.maxSheets = maxSheets; }
    public int getMaxCells() { return maxCells; }
    public void setMaxCells(int maxCells) { this.maxCells = maxCells; }
    public int getMaxSectionChars() { return maxSectionChars; }
    public void setMaxSectionChars(int maxSectionChars) { this.maxSectionChars = maxSectionChars; }
    public int getMaxSearchSize() { return maxSearchSize; }
    public void setMaxSearchSize(int maxSearchSize) { this.maxSearchSize = maxSearchSize; }
    public String getCryptoKey() { return cryptoKey; }
    public void setCryptoKey(String cryptoKey) { this.cryptoKey = cryptoKey; }
    public int getPreviewLimit() { return previewLimit; }
    public void setPreviewLimit(int previewLimit) { this.previewLimit = previewLimit; }
    public int getCollectBatchSize() { return collectBatchSize; }
    public void setCollectBatchSize(int collectBatchSize) { this.collectBatchSize = collectBatchSize; }
    public int getAnalysisBatchMaxItems() { return analysisBatchMaxItems; }
    public void setAnalysisBatchMaxItems(int analysisBatchMaxItems) { this.analysisBatchMaxItems = analysisBatchMaxItems; }
    public int getAnalysisBatchDefaultConcurrency() { return analysisBatchDefaultConcurrency; }
    public void setAnalysisBatchDefaultConcurrency(int analysisBatchDefaultConcurrency) {
        this.analysisBatchDefaultConcurrency = analysisBatchDefaultConcurrency;
    }
    public int getAnalysisBatchMaxConcurrency() { return analysisBatchMaxConcurrency; }
    public void setAnalysisBatchMaxConcurrency(int analysisBatchMaxConcurrency) {
        this.analysisBatchMaxConcurrency = analysisBatchMaxConcurrency;
    }
    public String getQaRoute() { return qaRoute; }
    public void setQaRoute(String qaRoute) { this.qaRoute = qaRoute; }
    public int getQaMaxInputTokens() { return qaMaxInputTokens; }
    public void setQaMaxInputTokens(int qaMaxInputTokens) { this.qaMaxInputTokens = qaMaxInputTokens; }
    public int getQaTimeoutSeconds() { return qaTimeoutSeconds; }
    public void setQaTimeoutSeconds(int qaTimeoutSeconds) { this.qaTimeoutSeconds = qaTimeoutSeconds; }
    public int getQaTopN() { return qaTopN; }
    public void setQaTopN(int qaTopN) { this.qaTopN = qaTopN; }
    public int getQaHistoryMessages() { return qaHistoryMessages; }
    public void setQaHistoryMessages(int qaHistoryMessages) { this.qaHistoryMessages = qaHistoryMessages; }
    public int getQaMaxMessagesPerSession() { return qaMaxMessagesPerSession; }
    public void setQaMaxMessagesPerSession(int qaMaxMessagesPerSession) {
        this.qaMaxMessagesPerSession = qaMaxMessagesPerSession;
    }
    public int getQaMaxMessageChars() { return qaMaxMessageChars; }
    public void setQaMaxMessageChars(int qaMaxMessageChars) { this.qaMaxMessageChars = qaMaxMessageChars; }
}
