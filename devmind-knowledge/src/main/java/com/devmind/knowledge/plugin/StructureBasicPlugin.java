package com.devmind.knowledge.plugin;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * CAP-119 FR-10 内置结构化分析插件：规则整理章节与静态字段，不调用模型。
 * M2 先作为模板可选的基础步骤；执行器在 FR-12 接入（当前发布校验可正常通过）。
 */
@Component
public class StructureBasicPlugin implements KnowledgeAnalysisPlugin {

    @Override
    public String pluginId() {
        return "structure-basic";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public String type() {
        return AnalysisContracts.TYPE_STRUCTURED;
    }

    @Override
    public String description() {
        return "规则结构整理：抽取章节树与静态字段，产出结构化分析底稿（不调用模型）";
    }

    @Override
    public List<AnalysisContracts.ConfigField> configSchema() {
        return List.of(
                AnalysisContracts.ConfigField.number("maxSections", "最大章节数（空=不限）", false),
                AnalysisContracts.ConfigField.string("headingPattern", "标题识别正则（空=默认）", false));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of(AnalysisContracts.INPUT_TEXT, AnalysisContracts.INPUT_OUTLINE);
    }

    @Override
    public List<String> producedOutputs() {
        return List.of(AnalysisContracts.OUTPUT_ANALYSIS, AnalysisContracts.OUTPUT_SECTION_MAP);
    }

    @Override
    public String outputSchema() {
        return """
                {"type":"object","properties":{
                  "sections":{"type":"array","items":{"type":"object","properties":{
                    "ref":{"type":"string"},"label":{"type":"string"},"level":{"type":"integer"}}}},
                  "staticFields":{"type":"object"}
                }}""";
    }
}
