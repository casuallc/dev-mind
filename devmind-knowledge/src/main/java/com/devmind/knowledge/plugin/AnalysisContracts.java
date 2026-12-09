package com.devmind.knowledge.plugin;

import java.util.List;

/**
 * CAP-119 FR-10 分析插件契约常量与配置字段类型。插件实现只依赖本类与
 * {@link KnowledgeAnalysisPlugin}，不接触知识模块内部实体。
 *
 * <p>输入/输出类型用于模板发布时的顺序校验：基础解析产物（{@link #INPUT_TEXT}、
 * {@link #INPUT_OUTLINE}、{@link #INPUT_SECTIONS}、{@link #INPUT_STATIC_FIELDS}）在分析链开始前
 * 已可用；后续步骤只能消费基础产物或前序步骤 {@link KnowledgeAnalysisPlugin#producedOutputs()}
 * 声明的输出。</p>
 */
public final class AnalysisContracts {

    private AnalysisContracts() {
    }

    /** 结构化插件：规则/模板驱动，不调用模型。 */
    public static final String TYPE_STRUCTURED = "STRUCTURED";
    /** AI 插件：声明提示词与结构化输出，执行端 M2 仅模型直连（M3 起可配 Runner）。 */
    public static final String TYPE_AI = "AI";

    /** 基础解析产物：正文。 */
    public static final String INPUT_TEXT = "TEXT";
    /** 基础解析产物：章节树。 */
    public static final String INPUT_OUTLINE = "OUTLINE";
    /** 基础解析产物：按章节读取的正文。 */
    public static final String INPUT_SECTIONS = "SECTIONS";
    /** 基础解析产物：标题/格式/来源字段等静态信息。 */
    public static final String INPUT_STATIC_FIELDS = "STATIC_FIELDS";

    /** 通用分析结果 JSON（结构化结论 + 证据 + 待核实项）。 */
    public static final String OUTPUT_ANALYSIS = "ANALYSIS_JSON";
    /** 摘要。 */
    public static final String OUTPUT_SUMMARY = "SUMMARY";
    /** 分类建议（业务领域/内容类型）。 */
    public static final String OUTPUT_CLASSIFICATION = "CLASSIFICATION_SUGGESTION";
    /** 候选知识条目。 */
    public static final String OUTPUT_CANDIDATES = "CANDIDATES";
    /** 章节归类/结构整理。 */
    public static final String OUTPUT_SECTION_MAP = "SECTION_MAP";
    /** FR-14 版本/环境差异（与同条件冲突区分）。 */
    public static final String OUTPUT_DIFFERENCES = "DIFFERENCES";
    /** FR-14 同条件冲突。 */
    public static final String OUTPUT_CONFLICTS = "CONFLICTS";
    /** FR-14 证据缺口（缺证/解析失败/版本未知）。 */
    public static final String OUTPUT_EVIDENCE_GAPS = "EVIDENCE_GAPS";

    /** AI 执行路由：模型直连（M2 唯一支持）。M3 增加 RUNNER。 */
    public static final String AI_ROUTE_MODEL = "MODEL";
    public static final String AI_ROUTE_RUNNER = "RUNNER";

    /**
     * 插件配置字段。SECRET 类型 M2 保留：分析插件如需外部凭据，应由模型端点承载；
     * 若后续确有插件级凭据，服务层按采集插件同口径加密落库。
     */
    public record ConfigField(String key, String label, String type, boolean required,
                              String defaultValue, String placeholder, List<String> options) {

        public static ConfigField string(String key, String label, boolean required) {
            return new ConfigField(key, label, "STRING", required, null, null, List.of());
        }

        public static ConfigField text(String key, String label, boolean required) {
            return new ConfigField(key, label, "TEXT", required, null, null, List.of());
        }

        public static ConfigField number(String key, String label, boolean required) {
            return new ConfigField(key, label, "NUMBER", required, null, null, List.of());
        }

        public static ConfigField bool(String key, String label, boolean required) {
            return new ConfigField(key, label, "BOOLEAN", required, null, null, List.of());
        }

        public static ConfigField select(String key, String label, boolean required, List<String> options) {
            return new ConfigField(key, label, "SELECT", required, null, null, options);
        }
    }
}
