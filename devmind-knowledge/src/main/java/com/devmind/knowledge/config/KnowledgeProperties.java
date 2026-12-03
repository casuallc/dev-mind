package com.devmind.knowledge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * devmind.knowledge.* — CAP-117 知识库重建 M1 配置。主类 @ConfigurationPropertiesScan 全局扫描，无需注册。
 */
@ConfigurationProperties(prefix = "devmind.knowledge")
public class KnowledgeProperties {

    private Upload upload = new Upload();
    private Parse parse = new Parse();

    public static class Upload {
        /** 单文件大小上限（字节，默认 20MB 对齐 attachment 默认上限；调大须同步调 devmind.attachment.max-size-mb） */
        private long maxFileBytes = 20L * 1024 * 1024;
        /** 解析产物字符数上限（默认 200 万字符），超限拒绝入库防超大文档拖垮 DB 与后续 AI 阅读 */
        private int maxParsedChars = 2_000_000;

        public long getMaxFileBytes() { return maxFileBytes; }
        public void setMaxFileBytes(long maxFileBytes) { this.maxFileBytes = maxFileBytes; }
        public int getMaxParsedChars() { return maxParsedChars; }
        public void setMaxParsedChars(int maxParsedChars) { this.maxParsedChars = maxParsedChars; }
    }

    public static class Parse {
        /** 解析任务重试次数（仅非终态异常；FileParseException 为终态不重试） */
        private int retryMaxAttempts = 2;
        /** 解析任务超时（毫秒） */
        private long timeoutMs = 300_000;

        public int getRetryMaxAttempts() { return retryMaxAttempts; }
        public void setRetryMaxAttempts(int retryMaxAttempts) { this.retryMaxAttempts = retryMaxAttempts; }
        public long getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(long timeoutMs) { this.timeoutMs = timeoutMs; }
    }

    public Upload getUpload() { return upload; }
    public void setUpload(Upload upload) { this.upload = upload; }
    public Parse getParse() { return parse; }
    public void setParse(Parse parse) { this.parse = parse; }
}
