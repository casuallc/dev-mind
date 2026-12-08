package com.devmind.knowledge.plugin;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * CAP-119 FR-10/FR-13 内置 AI 分析插件：统一的输入、提示词与结构化输出定义。
 *
 * <p>M2 执行端仅模型直连（{@link AnalysisContracts#AI_ROUTE_MODEL}）：模板发布时校验平台
 * 默认对话端点或步骤指定端点可用；端点缺失/停用即发布失败，不做静默降级。
 * 实际模型调用（{@code OpenAiCompatChatStream}/{@code OpenAiCompatToolChat}）在 FR-13 接入。</p>
 */
@Component
public class AiSummaryPlugin implements KnowledgeAnalysisPlugin {

    @Override
    public String pluginId() {
        return "ai-summary";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public String type() {
        return AnalysisContracts.TYPE_AI;
    }

    @Override
    public String description() {
        return "AI 摘要与候选知识：生成摘要、分类建议与候选知识，输出带证据位置的结构化结果";
    }

    @Override
    public List<AnalysisContracts.ConfigField> configSchema() {
        return List.of(
                AnalysisContracts.ConfigField.text("prompt", "附加提示词（空=使用内置提示）", false),
                AnalysisContracts.ConfigField.number("maxTokens", "输出 Token 预算（空=端点默认）", false),
                AnalysisContracts.ConfigField.number("temperature", "温度 0~2（空=端点默认）", false));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of(AnalysisContracts.INPUT_TEXT, AnalysisContracts.INPUT_OUTLINE);
    }

    @Override
    public List<String> producedOutputs() {
        return List.of(AnalysisContracts.OUTPUT_SUMMARY, AnalysisContracts.OUTPUT_CLASSIFICATION,
                AnalysisContracts.OUTPUT_CANDIDATES);
    }

    @Override
    public String outputSchema() {
        return """
                {"type":"object","properties":{
                  "summary":{"type":"string"},
                  "classification":{"type":"object","properties":{
                    "businessDomains":{"type":"array","items":{"type":"string"}},
                    "contentTypes":{"type":"array","items":{"type":"string"}}}},
                  "candidates":{"type":"array","items":{"type":"object","properties":{
                    "title":{"type":"string"},"conclusion":{"type":"string"},
                    "evidence":{"type":"array","items":{"type":"object","properties":{
                      "revisionId":{"type":"string"},"locatorType":{"type":"string"},
                      "locator":{"type":"string"},"quote":{"type":"string"}}}}}}},
                  "pendingReview":{"type":"array","items":{"type":"string"}}
                }}""";
    }
}
