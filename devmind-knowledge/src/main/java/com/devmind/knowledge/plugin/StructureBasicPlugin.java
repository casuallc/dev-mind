package com.devmind.knowledge.plugin;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * CAP-119 FR-12 内置结构化分析插件：按规则整理章节树与静态字段，不调用模型。
 *
 * <p>输入取自基础解析正文与目录；{@code headingPattern} 可过滤章节标题，
 * {@code maxSections} 限定保留章节数（不修改正文）。产物为
 * {@code ANALYSIS_JSON}（sectionCount + sections + staticFields）并同时以
 * {@code SECTION_MAP} 暴露章节列表供后续步骤消费。</p>
 */
@Component
public class StructureBasicPlugin implements KnowledgeAnalysisPlugin, KnowledgeAnalysisStepExecutor {

    private final ObjectMapper mapper;

    public StructureBasicPlugin(ObjectMapper mapper) {
        this.mapper = mapper;
    }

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

    @Override
    public AnalysisStepResult execute(AnalysisStepInput input) {
        if (input.text() == null || input.text().isBlank()) {
            throw new IllegalStateException("基础解析正文为空，无法整理结构");
        }
        Pattern filter = headingPattern(input.config());
        int max = maxSections(input.config());

        List<Map<String, Object>> sections = new ArrayList<>();
        for (Map<String, Object> section : input.outline() == null ? List.<Map<String, Object>>of() : input.outline()) {
            String label = section.get("label") == null ? "" : String.valueOf(section.get("label"));
            if (filter != null && !filter.matcher(label).find()) {
                continue;
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ref", section.get("ref"));
            out.put("label", label);
            out.put("level", headingLevel(input.text(), section));
            sections.add(out);
            if (max > 0 && sections.size() >= max) {
                break;
            }
        }

        ObjectNode body = mapper.createObjectNode();
        body.put("sectionCount", sections.size());
        ArrayNode arr = body.putArray("sections");
        for (Map<String, Object> section : sections) {
            ObjectNode node = arr.addObject();
            node.put("ref", string(section.get("ref")));
            node.put("label", string(section.get("label")));
            node.put("level", integer(section.get("level")));
        }
        ObjectNode fields = body.putObject("staticFields");
        input.staticFields().forEach(fields::put);

        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put(AnalysisContracts.OUTPUT_SECTION_MAP, sections);
        outputs.put(AnalysisContracts.OUTPUT_ANALYSIS, readJson(body));
        return new AnalysisStepResult(mapper.writeValueAsString(body), outputs);
    }

    private Object readJson(ObjectNode body) {
        return mapper.readValue(mapper.writeValueAsString(body), Object.class);
    }

    /** 章节层级：MD/TXT 标题行以 # 数量识别，无标题结构按 1 级处理。 */
    private static int headingLevel(String text, Map<String, Object> section) {
        Object start = section.get("start");
        if (!(start instanceof Number number)) {
            return 1;
        }
        int index = number.intValue();
        if (index < 0 || index >= text.length()) {
            return 1;
        }
        int level = 0;
        while (index + level < text.length() && text.charAt(index + level) == '#') {
            level++;
        }
        return level == 0 ? 1 : Math.min(level, 6);
    }

    private static Pattern headingPattern(Map<String, String> config) {
        String raw = config == null ? null : config.get("headingPattern");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Pattern.compile(raw.trim());
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("headingPattern 不是合法正则: " + raw.trim(), e);
        }
    }

    private static int maxSections(Map<String, String> config) {
        String raw = config == null ? null : config.get("maxSections");
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("maxSections 必须是整数: " + raw.trim(), e);
        }
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int integer(Object value) {
        return value instanceof Number number ? number.intValue() : 1;
    }
}
