package com.devmind.knowledge.plugin;

import com.devmind.common.agent.tool.ToolCall;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.common.model.OpenAiCompatToolChat;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * CAP-119 FR-10/FR-13 内置 AI 分析插件：统一的输入、提示词与结构化输出定义。
 *
 * <p>M2 执行端仅模型直连（{@link AnalysisContracts#AI_ROUTE_MODEL}）：通过
 * {@link ModelEndpointProvider} 定位 CHAT 端点（步骤指定端点优先，否则平台默认），缺失/停用/
 * 非对话/假端点一律步骤失败，不静默降级。正文与结构化结果经
 * {@link OpenAiCompatToolChat} 一次调用取得（function calling），模型不支持工具时回落
 * 正文 JSON；不使用会截断正文的 {@code OpenAiCompatChat}。</p>
 *
 * <p>输入预算：步骤可用 {@code sectionRefs} 选择目录中的章节（按基础解析的 start/end 精确取文，
 * 不做静默截断），{@code maxInputTokens} 限定输入 Token（默认 12000）；超预算直接失败并提示
 * 缩小章节范围或提高预算。结构化结果校验输出形状、引用存在性（locator ∈ 目录 ref）与授权范围
 * （证据只能指向本次任务的资料修订）。</p>
 */
@Component
public class AiSummaryPlugin implements KnowledgeAnalysisPlugin, KnowledgeAnalysisStepExecutor {

    static final String TOOL_NAME = "emit_analysis";
    static final int DEFAULT_MAX_INPUT_TOKENS = 12_000;
    static final double DEFAULT_TEMPERATURE = 0.2;

    private static final Set<String> LOCATOR_TYPES = Set.of("SECTION", "PAGE", "CELL", "LINE");
    private static final int MAX_QUOTE_CHARS = 100_000;

    private final ObjectProvider<ModelEndpointProvider> endpointProvider;
    private final ObjectMapper mapper;

    public AiSummaryPlugin(ObjectProvider<ModelEndpointProvider> endpointProvider, ObjectMapper mapper) {
        this.endpointProvider = endpointProvider;
        this.mapper = mapper;
    }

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
                AnalysisContracts.ConfigField.text("sectionRefs",
                        "章节引用（目录 ref 逗号分隔；空=全文；超预算时用它缩小范围）", false),
                AnalysisContracts.ConfigField.number("maxInputTokens",
                        "输入 Token 预算（默认 " + DEFAULT_MAX_INPUT_TOKENS + "，超预算报错不截断）", false),
                AnalysisContracts.ConfigField.number("maxTokens", "输出 Token 预算（空=端点默认）", false),
                AnalysisContracts.ConfigField.number("temperature", "温度 0~2（空=0.2）", false));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of(AnalysisContracts.INPUT_TEXT, AnalysisContracts.INPUT_OUTLINE);
    }

    @Override
    public List<String> producedOutputs() {
        return List.of(AnalysisContracts.OUTPUT_SUMMARY, AnalysisContracts.OUTPUT_CLASSIFICATION,
                AnalysisContracts.OUTPUT_CANDIDATES, AnalysisContracts.OUTPUT_ANALYSIS);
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

    // ---------------- 执行 ----------------

    @Override
    public AnalysisStepResult execute(AnalysisStepInput input) {
        if (input.aiRoute() != null && !AnalysisContracts.AI_ROUTE_MODEL.equals(input.aiRoute())) {
            throw new IllegalStateException("AI 执行路由 " + input.aiRoute()
                    + " 不受支持（M2 仅支持模型直连 MODEL）");
        }
        Settings settings = settings(input.config());
        ModelEndpointView endpoint = resolveEndpoint(input.modelEndpointId());
        SelectedText selected = selectText(input);

        String system = systemPrompt(input, settings);
        String user = userPrompt(input, selected, settings);
        int estimatedInput = estimateTokens(system) + estimateTokens(user);
        if (estimatedInput > settings.maxInputTokens) {
            throw new IllegalStateException("输入约 " + estimatedInput + " tokens（已选正文 "
                    + selected.text().length() + " 字符），超过步骤预算 "
                    + settings.maxInputTokens + " tokens；请用 sectionRefs 缩小章节范围或提高"
                    + " maxInputTokens（正文未截断）");
        }

        List<OpenAiCompatToolChat.Message> messages = List.of(
                OpenAiCompatToolChat.Message.system(system),
                OpenAiCompatToolChat.Message.user(user));
        List<OpenAiCompatToolChat.ToolDef> tools = List.of(new OpenAiCompatToolChat.ToolDef(
                TOOL_NAME, "提交结构化分析结果（summary/classification/candidates/pendingReview）",
                outputSchema()));

        OpenAiCompatToolChat.Options options = new OpenAiCompatToolChat.Options(
                endpoint.baseUrl(), endpoint.apiKey(), endpoint.model(),
                endpoint.timeoutSeconds(), settings.temperature);
        OpenAiCompatToolChat.Completion completion =
                OpenAiCompatToolChat.complete(options, messages, tools);
        StructuredResult structured = structured(completion);
        Map<String, Object> body = validate(structured.body(), input, selected.outlineRefs());

        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put(AnalysisContracts.OUTPUT_SUMMARY, body.get("summary"));
        outputs.put(AnalysisContracts.OUTPUT_CLASSIFICATION, body.get("classification"));
        outputs.put(AnalysisContracts.OUTPUT_CANDIDATES, body.get("candidates"));
        outputs.put(AnalysisContracts.OUTPUT_ANALYSIS, body);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("endpointId", endpoint.id());
        params.put("model", endpoint.model());
        params.put("temperature", settings.temperature);
        params.put("maxInputTokens", settings.maxInputTokens);
        params.put("maxOutputTokens", settings.maxTokens);
        params.put("sectionRefs", selected.requestedRefs());
        params.put("inputRevisionId", input.revisionId());
        params.put("inputChars", selected.text().length());
        params.put("estimatedInputTokens", estimatedInput);
        params.put("promptTokens", completion.promptTokens());
        params.put("completionTokens", completion.completionTokens());
        params.put("finishReason", completion.finishReason());
        params.put("structuredVia", structured.via());

        return new AnalysisStepResult(mapper.writeValueAsString(body), outputs,
                endpoint.id(), endpoint.model(), mapper.writeValueAsString(params));
    }

    /** 端点解析：步骤指定 ID 优先（不回落到默认），否则取平台默认对话端点；不可用即失败。 */
    private ModelEndpointView resolveEndpoint(Long endpointId) {
        ModelEndpointProvider provider = endpointProvider.getIfAvailable();
        if (provider == null) {
            throw new IllegalStateException("平台未装配模型端点能力，AI 步骤无法执行");
        }
        Optional<ModelEndpointView> resolved = endpointId != null
                ? provider.activeEndpoint(endpointId)
                : provider.defaultEndpoint(ModelEndpointView.KIND_CHAT);
        if (resolved.isEmpty()) {
            throw new IllegalStateException(endpointId != null
                    ? "步骤指定的模型端点不存在或已停用: " + endpointId
                    : "平台未配置默认对话模型端点，AI 步骤无法执行");
        }
        ModelEndpointView endpoint = resolved.get();
        if (!endpoint.chat()) {
            throw new IllegalStateException("模型端点不是对话端点: " + endpoint.id());
        }
        if (endpoint.mock()) {
            throw new IllegalStateException("模型端点 " + endpoint.id() + " 为 mock 假端点，不能用于知识分析");
        }
        if (endpoint.baseUrl() == null || endpoint.baseUrl().isBlank()) {
            throw new IllegalStateException("模型端点未配置 baseUrl: " + endpoint.id());
        }
        return endpoint;
    }

    // ---------------- 输入选择与预算 ----------------

    /**
     * 章节选择：{@code sectionRefs} 为空取全文；否则按目录 start/end 精确拼接所选章节
     * （含章节标题行），引用不存在直接失败并给出可用 ref。不做静默截断。
     */
    private SelectedText selectText(AnalysisStepInput input) {
        String full = input.text() == null ? "" : input.text();
        if (full.isBlank()) {
            throw new IllegalStateException("基础解析正文为空，无法执行 AI 分析");
        }
        Map<String, Map<String, Object>> byRef = new LinkedHashMap<>();
        for (Map<String, Object> section : input.outline() == null
                ? List.<Map<String, Object>>of() : input.outline()) {
            String ref = string(section.get("ref"));
            if (ref != null && !ref.isBlank()) {
                byRef.put(ref, section);
            }
        }
        List<String> requested = sectionRefs(input.config());
        List<String> missing = requested.stream().filter(r -> !byRef.containsKey(r)).toList();
        if (!missing.isEmpty()) {
            throw new IllegalStateException("sectionRefs 引用了不存在的章节: "
                    + String.join(", ", missing)
                    + (byRef.isEmpty() ? "（当前资料没有目录引用）"
                    : "（可用: " + String.join(", ", byRef.keySet()) + "）"));
        }
        if (requested.isEmpty()) {
            // 全文模式仍以目录 ref 作为证据存在性校验的已知集合（提示词里列的就是这些 ref）
            return new SelectedText(full, List.of(), List.copyOf(byRef.keySet()));
        }
        StringBuilder text = new StringBuilder();
        for (String ref : requested) {
            Map<String, Object> section = byRef.get(ref);
            int start = Math.max(0, Math.min(intOf(section.get("start"), 0), full.length()));
            int end = Math.max(start, Math.min(intOf(section.get("end"), full.length()), full.length()));
            if (text.length() > 0) {
                text.append("\n\n");
            }
            String label = string(section.get("label"));
            text.append('[').append(ref).append("] ")
                    .append(label == null ? "" : label).append('\n')
                    .append(full, start, end);
        }
        // 指定章节时证据只能引用已选章节（引用越界即无法核验）
        return new SelectedText(text.toString(), List.copyOf(requested), List.copyOf(requested));
    }

    /** 粗估 Token：CJK 字符按 1 token，其它字符按 4 字符 1 token；只用于预算判断（宁可高估）。 */
    static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (isCjk(text.charAt(i))) {
                cjk++;
            } else {
                other++;
            }
        }
        return cjk + (other + 3) / 4;
    }

    private static boolean isCjk(char ch) {
        return (ch >= 0x4E00 && ch <= 0x9FFF) || (ch >= 0x3400 && ch <= 0x4DBF)
                || (ch >= 0x3000 && ch <= 0x303F) || (ch >= 0xFF00 && ch <= 0xFFEF)
                || (ch >= 0x3040 && ch <= 0x30FF) || (ch >= 0xAC00 && ch <= 0xD7AF);
    }

    // ---------------- 提示词 ----------------

    private String systemPrompt(AnalysisStepInput input, Settings settings) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是知识分析助手。基于给定资料生成结构化分析结果，只输出可核验的事实与结论。\n")
                .append("必须调用工具 ").append(TOOL_NAME).append(" 提交结果，不要输出额外解释。\n")
                .append("要求：\n")
                .append("1. summary 为资料摘要。\n")
                .append("2. classification 给出 businessDomains 与 contentTypes 建议（字符串数组）。\n")
                .append("3. candidates 为候选知识条目，每项含 title、conclusion、evidence（至少一条）。\n")
                .append("4. 每条 evidence：revisionId 必须等于 ").append(input.revisionId())
                .append("；locator 必须取自下方目录引用；quote 为正文原文片段，不得改写。\n")
                .append("5. 无法核实或证据不足的内容放入 pendingReview，不要编造证据。\n");
        if (settings.maxTokens != null) {
            prompt.append("6. 输出 JSON 控制在约 ").append(settings.maxTokens).append(" tokens 以内。\n");
        }
        return prompt.toString();
    }

    private String userPrompt(AnalysisStepInput input, SelectedText selected, Settings settings) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("资料修订：").append(input.revisionId()).append('\n')
                .append("标题：").append(input.title() == null ? "" : input.title()).append('\n')
                .append("格式：").append(input.format() == null ? "" : input.format()).append('\n');
        if (input.staticFields() != null && !input.staticFields().isEmpty()) {
            prompt.append("静态字段：").append(mapper.writeValueAsString(input.staticFields())).append('\n');
        }
        prompt.append("目录引用：\n");
        for (Map<String, Object> section : input.outline() == null
                ? List.<Map<String, Object>>of() : input.outline()) {
            String ref = string(section.get("ref"));
            if (ref == null) {
                continue;
            }
            prompt.append("- ").append(ref).append(' ')
                    .append(string(section.get("label")) == null ? "" : string(section.get("label")))
                    .append('\n');
        }
        if (settings.prompt != null) {
            prompt.append("附加要求：").append(settings.prompt).append('\n');
        }
        prompt.append("资料正文（").append(selected.text().length()).append(" 字符）：\n<<<\n")
                .append(selected.text()).append("\n>>>\n");
        return prompt.toString();
    }

    // ---------------- 结构化结果 ----------------

    /** 优先取工具调用参数；模型不支持工具时回落正文 JSON（剥离代码围栏）。 */
    private StructuredResult structured(OpenAiCompatToolChat.Completion completion) {
        if (completion.hasToolCalls()) {
            for (ToolCall call : completion.toolCalls()) {
                if (TOOL_NAME.equals(call.name())) {
                    if (call.args() == null || call.args().isEmpty()) {
                        throw new IllegalStateException("模型调用 " + TOOL_NAME + " 但参数为空");
                    }
                    return new StructuredResult(call.args(), "tool");
                }
            }
            throw new IllegalStateException("模型返回了工具调用，但不是 " + TOOL_NAME
                    + "（实际: " + completion.toolCalls().stream().map(ToolCall::name).toList() + "）");
        }
        String content = stripFences(completion.content());
        if (content.isBlank()) {
            throw new IllegalStateException("模型未返回结构化结果（既未调用 " + TOOL_NAME + "，正文也为空）");
        }
        try {
            Map<String, Object> parsed = mapper.readValue(content, new TypeReference<>() {
            });
            if (parsed == null) {
                throw new IllegalStateException("模型返回的结构化结果不是 JSON 对象");
            }
            return new StructuredResult(parsed, "content");
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException) {
                throw e;
            }
            throw new IllegalStateException("模型未调用 " + TOOL_NAME
                    + "，正文也不是合法 JSON 对象: " + clip(content));
        }
    }

    /** 校验并规范化结构化结果：形状、证据归属（授权范围）与目录引用存在性。 */
    private Map<String, Object> validate(Map<String, Object> raw, AnalysisStepInput input,
                                         List<String> knownRefs) {
        Map<String, Object> out = new LinkedHashMap<>();

        String summary = text(raw.get("summary"));
        if (summary == null) {
            throw new IllegalStateException("结构化结果缺少 summary（非空字符串）");
        }
        out.put("summary", summary);

        Map<String, Object> classification = new LinkedHashMap<>();
        Object rawClassification = raw.get("classification");
        if (rawClassification != null) {
            if (!(rawClassification instanceof Map<?, ?> map)) {
                throw new IllegalStateException("结构化结果 classification 必须是对象");
            }
            classification.put("businessDomains", stringList(map.get("businessDomains"), "classification.businessDomains"));
            classification.put("contentTypes", stringList(map.get("contentTypes"), "classification.contentTypes"));
        } else {
            classification.put("businessDomains", List.of());
            classification.put("contentTypes", List.of());
        }
        out.put("classification", classification);

        List<Map<String, Object>> candidates = new ArrayList<>();
        Object rawCandidates = raw.get("candidates");
        if (rawCandidates != null) {
            if (!(rawCandidates instanceof List<?> list)) {
                throw new IllegalStateException("结构化结果 candidates 必须是数组");
            }
            int index = 0;
            for (Object value : list) {
                index++;
                if (!(value instanceof Map<?, ?> candidate)) {
                    throw new IllegalStateException("candidates[" + index + "] 必须是对象");
                }
                candidates.add(candidate(index, candidate, input, knownRefs));
            }
        }
        out.put("candidates", candidates);

        List<String> pendingReview = new ArrayList<>();
        Object rawPending = raw.get("pendingReview");
        if (rawPending != null) {
            if (!(rawPending instanceof List<?> list)) {
                throw new IllegalStateException("结构化结果 pendingReview 必须是数组");
            }
            for (Object value : list) {
                String item = text(value);
                if (item != null) {
                    pendingReview.add(item);
                }
            }
        }
        out.put("pendingReview", pendingReview);
        return out;
    }

    private Map<String, Object> candidate(int index, Map<?, ?> raw, AnalysisStepInput input,
                                          List<String> knownRefs) {
        String where = "candidates[" + index + "]";
        String title = text(raw.get("title"));
        if (title == null) {
            throw new IllegalStateException(where + ".title 不能为空");
        }
        String conclusion = text(raw.get("conclusion"));
        if (conclusion == null) {
            throw new IllegalStateException(where + ".conclusion 不能为空");
        }
        Object rawEvidence = raw.get("evidence");
        if (!(rawEvidence instanceof List<?> evidenceList) || evidenceList.isEmpty()) {
            throw new IllegalStateException(where + ".evidence 至少需要一条（资料修订 + 原文位置）");
        }
        List<Map<String, Object>> evidence = new ArrayList<>();
        int evidenceIndex = 0;
        for (Object value : evidenceList) {
            evidenceIndex++;
            if (!(value instanceof Map<?, ?> item)) {
                throw new IllegalStateException(where + ".evidence[" + evidenceIndex + "] 必须是对象");
            }
            evidence.add(evidence(where + ".evidence[" + evidenceIndex + "]", item, input, knownRefs));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", title);
        out.put("conclusion", conclusion);
        out.put("evidence", evidence);
        return out;
    }

    private Map<String, Object> evidence(String where, Map<?, ?> raw, AnalysisStepInput input,
                                         List<String> knownRefs) {
        String revisionId = text(raw.get("revisionId"));
        if (revisionId == null) {
            throw new IllegalStateException(where + ".revisionId 不能为空");
        }
        if (!revisionId.equals(input.revisionId())) {
            throw new IllegalStateException(where + ".revisionId 超出本次任务授权范围: " + revisionId
                    + "（本次只授权修订 " + input.revisionId() + "）");
        }
        String locator = text(raw.get("locator"));
        if (locator == null) {
            throw new IllegalStateException(where + ".locator 不能为空");
        }
        if (!knownRefs.isEmpty() && !knownRefs.contains(locator)) {
            throw new IllegalStateException(where + ".locator 引用了不存在的章节: " + locator
                    + "（可用: " + String.join(", ", knownRefs) + "）");
        }
        String quote = text(raw.get("quote"));
        if (quote == null) {
            throw new IllegalStateException(where + ".quote 不能为空（须为正文原文片段）");
        }
        if (quote.length() > MAX_QUOTE_CHARS) {
            throw new IllegalStateException(where + ".quote 超过 " + MAX_QUOTE_CHARS + " 字符");
        }
        String locatorType = text(raw.get("locatorType"));
        locatorType = locatorType == null ? null : locatorType.toUpperCase(Locale.ROOT);
        if (locatorType == null) {
            locatorType = "SECTION";
        } else if (!LOCATOR_TYPES.contains(locatorType)) {
            throw new IllegalStateException(where + ".locatorType 仅支持 SECTION/PAGE/CELL/LINE: "
                    + locatorType);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("revisionId", revisionId);
        out.put("locatorType", locatorType);
        out.put("locator", locator);
        out.put("quote", quote);
        return out;
    }

    // ---------------- 配置 ----------------

    private Settings settings(Map<String, String> config) {
        Map<String, String> values = config == null ? Map.of() : config;
        int maxInput = positiveInt(values.get("maxInputTokens"), "maxInputTokens",
                DEFAULT_MAX_INPUT_TOKENS);
        Integer maxOutput = values.get("maxTokens") == null || values.get("maxTokens").isBlank()
                ? null : positiveInt(values.get("maxTokens"), "maxTokens", 0);
        double temperature = DEFAULT_TEMPERATURE;
        String rawTemperature = values.get("temperature");
        if (rawTemperature != null && !rawTemperature.isBlank()) {
            try {
                temperature = Double.parseDouble(rawTemperature.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("temperature 必须是数字: " + rawTemperature.trim(), e);
            }
            if (temperature < 0 || temperature > 2) {
                throw new IllegalArgumentException("temperature 须在 0~2: " + temperature);
            }
        }
        String prompt = values.get("prompt") == null || values.get("prompt").isBlank()
                ? null : values.get("prompt").trim();
        return new Settings(maxInput, maxOutput, temperature, prompt);
    }

    private static int positiveInt(String raw, String key, int defaultValue) {
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            if (value <= 0) {
                throw new IllegalArgumentException(key + " 必须是正整数: " + raw.trim());
            }
            return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须是正整数: " + raw.trim(), e);
        }
    }

    /** sectionRefs：兼容中英文逗号、顿号与空白分隔。 */
    static List<String> sectionRefs(Map<String, String> config) {
        String raw = config == null ? null : config.get("sectionRefs");
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> refs = new LinkedHashSet<>();
        for (String part : raw.split("[,，、\\s]+")) {
            if (!part.isBlank()) {
                refs.add(part.trim());
            }
        }
        return List.copyOf(refs);
    }

    // ---------------- 工具 ----------------

    private static String stripFences(String content) {
        String text = content == null ? "" : content.trim();
        if (!text.startsWith("```")) {
            return text;
        }
        int newline = text.indexOf('\n');
        if (newline < 0) {
            return text;
        }
        text = text.substring(newline + 1);
        int fence = text.lastIndexOf("```");
        return fence >= 0 ? text.substring(0, fence).trim() : text.trim();
    }

    private static List<String> stringList(Object value, String where) {
        if (value == null) {
            return List.of();
        }
        if (!(value instanceof List<?> list)) {
            throw new IllegalStateException("结构化结果 " + where + " 必须是字符串数组");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            String text = text(item);
            if (text != null) {
                out.add(text);
            }
        }
        return out;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static int intOf(Object value, int defaultValue) {
        return value instanceof Number number ? number.intValue() : defaultValue;
    }

    private static String clip(String text) {
        String collapsed = text.replaceAll("\\s+", " ").trim();
        return collapsed.length() <= 200 ? collapsed : collapsed.substring(0, 200) + "…";
    }

    private record Settings(int maxInputTokens, Integer maxTokens, double temperature, String prompt) {
    }

    private record SelectedText(String text, List<String> requestedRefs, List<String> outlineRefs) {
    }

    private record StructuredResult(Map<String, Object> body, String via) {
    }
}
