package com.devmind.knowledge.plugin;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-07 采集插件契约类型。插件实现只依赖本类与 {@link KnowledgeCollectionPlugin}，
 * 不接触知识模块内部实体；配置一律以键值串传递，secret 字段由服务层解密后传入。
 */
public final class CollectionContracts {

    private CollectionContracts() {
    }

    /** 配置字段类型：STRING/TEXT/SECRET/NUMBER/BOOLEAN/SELECT。SECRET 字段密文落库、界面脱敏。 */
    public record ConfigField(String key, String label, String type, boolean required,
                              String defaultValue, String placeholder, List<String> options) {

        public static ConfigField string(String key, String label, boolean required) {
            return new ConfigField(key, label, "STRING", required, null, null, List.of());
        }

        public static ConfigField text(String key, String label, boolean required) {
            return new ConfigField(key, label, "TEXT", required, null, null, List.of());
        }

        public static ConfigField secret(String key, String label, boolean required) {
            return new ConfigField(key, label, "SECRET", required, null, null, List.of());
        }
    }

    /** 连接测试结果。 */
    public record TestResult(boolean ok, String message) {

        public static TestResult ok(String message) {
            return new TestResult(true, message);
        }

        public static TestResult fail(String message) {
            return new TestResult(false, message);
        }
    }

    /** 范围预览条目（不落库）。 */
    public record PreviewItem(String sourceRecordId, String sourceRevision, String title,
                              String format, Instant sourceUpdatedAt) {
    }

    /** 范围预览结果；message 可给出来源侧补充说明。 */
    public record PreviewResult(List<PreviewItem> items, boolean limited, String message) {
    }

    /**
     * 采集条目。textContent 与 fileBytes 二选一（文件优先）；cursorAfter 为该条目在来源中的
     * 位置游标（含本条目已确认），服务层据此把来源游标推进到最后一个连续成功条目。
     */
    public record CollectItem(String sourceRecordId, String sourceRevision, String title,
                              String format, String textContent, byte[] fileBytes,
                              String fileName, String fileContentType,
                              String sourceUrl, String sourceLocation, Instant sourceUpdatedAt,
                              List<String> businessDomains, List<String> contentTypes,
                              List<String> tags, Map<String, Object> sourceFields,
                              String cursorAfter) {
    }

    /** 一次拉取结果；hasMore=true 表示来源还有更多条目，服务层会继续拉取。 */
    public record CollectResult(List<CollectItem> items, boolean hasMore) {
    }
}
