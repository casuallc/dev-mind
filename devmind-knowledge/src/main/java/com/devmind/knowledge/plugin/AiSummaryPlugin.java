package com.devmind.knowledge.plugin;

import com.devmind.common.agent.OneShotAgentRunner;
import com.devmind.common.agent.tool.ToolCall;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.common.model.OpenAiCompatToolChat;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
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
 * CAP-119 FR-10/FR-13/FR-14 内置 AI 分析插件：统一的输入、提示词与结构化输出定义。
 *
 * <p>执行端两条后端，由步骤快照的 {@code aiRoute} 显式选择，不自动切换：</p>
 * <ul>
 *   <li>{@link AnalysisContracts#AI_ROUTE_MODEL} 模型直连（M2）：通过
 *       {@link ModelEndpointProvider} 定位 CHAT 端点（步骤指定端点优先，否则平台默认），缺失/
 *       停用/非对话/假端点一律步骤失败，不静默降级。正文与结构化结果经
 *       {@link OpenAiCompatToolChat} function calling 取得，模型不支持工具时回落
 *       正文 JSON；目标工具参数为空且正文不可用时，移除 tools 后仅重试一次纯 JSON 输出；不使用会截断正文的 {@code OpenAiCompatChat}。</li>
 *   <li>{@link AnalysisContracts#AI_ROUTE_RUNNER} Agent Runner（FR-17）：服务端把授权材料
 *       内联进 prompt（同样的章节选择与输入预算，超预算报错不截断），经
 *       {@link OneShotAgentRunner} 在只读（plan）一次性会话中执行；Runner 未装配/启动失败/
 *       超时即步骤失败，<b>不自动切回模型直连</b>。结果按正文 JSON 解析并走与模型直连相同的
 *       FR-13 校验（形状、引用存在性、授权范围），会话 ID 落步骤快照。</li>
 * </ul>
 *
 * <p>输入预算：步骤可用 {@code sectionRefs} 选择主资料目录中的章节（按基础解析的 start/end
 * 精确取文，不做静默截断）；多资料任务下其余授权资料按全文参与，预算按全部正文合计。
 * {@code maxInputTokens} 限定输入 Token（默认 12000）；超预算直接失败并提示缩小章节范围或
 * 提高预算。结构化结果校验输出形状、引用存在性（locator ∈ 对应资料的目录 ref）与授权范围
 * （证据只能指向本次任务授权的资料修订）；解析失败或版本未知的内容标记待核实。</p>
 */
@Component
public class AiSummaryPlugin implements KnowledgeAnalysisPlugin, KnowledgeAnalysisStepExecutor {

    static final String TOOL_NAME = "emit_analysis";
    static final int DEFAULT_MAX_INPUT_TOKENS = 12_000;
    static final double DEFAULT_TEMPERATURE = 0.2;
    /** FR-18 提示词/输出契约版本：提示词或校验规则变化时递增，令历史分析产物失效重算。 */
    static final String PROMPT_VERSION = "2026-12-18";

    private static final Set<String> LOCATOR_TYPES = Set.of("SECTION", "PAGE", "CELL", "LINE");
    private static final Set<String> DIFFERENCE_TYPES = Set.of("VERSION", "ENVIRONMENT", "OTHER");
    private static final int MAX_QUOTE_CHARS = 100_000;

    private final ObjectProvider<ModelEndpointProvider> endpointProvider;
    private final ObjectProvider<OneShotAgentRunner> runnerProvider;
    private final KnowledgeBusinessDomainRepository businessDomains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final ObjectMapper mapper;

    public AiSummaryPlugin(ObjectProvider<ModelEndpointProvider> endpointProvider,
                           ObjectProvider<OneShotAgentRunner> runnerProvider,
                           KnowledgeBusinessDomainRepository businessDomains,
                           KnowledgeContentTypeRepository contentTypes,
                           ObjectMapper mapper) {
        this.endpointProvider = endpointProvider;
        this.runnerProvider = runnerProvider;
        this.businessDomains = businessDomains;
        this.contentTypes = contentTypes;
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
    public String promptVersion() {
        return PROMPT_VERSION;
    }

    /**
     * FR-18 执行依赖：Runner 路由固定 {@code runner}；模型直连按与执行端一致的解析规则给出
     * 端点 ID/模型/baseUrl（端点不可用时返回 unresolved，执行阶段仍会给出明确的失败原因）。
     */
    @Override
    public String executionComponent(String aiRoute, Long modelEndpointId) {
        String route = aiRoute == null || aiRoute.isBlank() ? AnalysisContracts.AI_ROUTE_MODEL
                : aiRoute.trim().toUpperCase(Locale.ROOT);
        if (AnalysisContracts.AI_ROUTE_RUNNER.equals(route)) {
            return "runner";
        }
        if (!AnalysisContracts.AI_ROUTE_MODEL.equals(route)) {
            return "route:" + route;
        }
        try {
            ModelEndpointView endpoint = resolveEndpoint(modelEndpointId);
            return "model:" + endpoint.id() + '@' + endpoint.model()
                    + " | " + endpoint.baseUrl();
        } catch (RuntimeException e) {
            return "model:unresolved:" + (modelEndpointId == null ? "default" : modelEndpointId);
        }
    }

    @Override
    public String type() {
        return AnalysisContracts.TYPE_AI;
    }

    @Override
    public String description() {
        return "AI 内容理解：生成摘要、分类建议、候选知识（含适用条件）、版本/环境差异、"
                + "同条件冲突与证据缺口，输出带证据位置与待核实标记的结构化结果";
    }

    @Override
    public List<AnalysisContracts.ConfigField> configSchema() {
        return List.of(
                AnalysisContracts.ConfigField.text("prompt", "附加提示词（空=使用内置提示）", false),
                AnalysisContracts.ConfigField.text("sectionRefs",
                        "主资料章节引用（目录 ref 逗号分隔；空=全文；超预算时用它缩小范围）", false),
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
                AnalysisContracts.OUTPUT_CANDIDATES, AnalysisContracts.OUTPUT_DIFFERENCES,
                AnalysisContracts.OUTPUT_CONFLICTS, AnalysisContracts.OUTPUT_EVIDENCE_GAPS,
                AnalysisContracts.OUTPUT_ANALYSIS);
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
                    "applicability":{"type":"array","items":{"type":"object","properties":{
                      "dimension":{"type":"string"},"operator":{"type":"string"},
                      "value":{"type":"string"},"startValue":{"type":"string"},
                      "endValue":{"type":"string"},"unit":{"type":"string"}}}},
                    "needsVerification":{"type":"boolean"},
                    "evidence":{"type":"array","items":{"type":"object","properties":{
                      "revisionId":{"type":"string"},"locatorType":{"type":"string"},
                      "locator":{"type":"string"},"quote":{"type":"string"}}}}}}},
                  "differences":{"type":"array","items":{"type":"object","properties":{
                    "type":{"type":"string"},"description":{"type":"string"},
                    "needsVerification":{"type":"boolean"},
                    "evidence":{"type":"array","items":{"type":"object","properties":{
                      "revisionId":{"type":"string"},"locatorType":{"type":"string"},
                      "locator":{"type":"string"},"quote":{"type":"string"}}}}}}},
                  "conflicts":{"type":"array","items":{"type":"object","properties":{
                    "description":{"type":"string"},"needsVerification":{"type":"boolean"},
                    "evidence":{"type":"array","items":{"type":"object","properties":{
                      "revisionId":{"type":"string"},"locatorType":{"type":"string"},
                      "locator":{"type":"string"},"quote":{"type":"string"}}}}}}},
                  "evidenceGaps":{"type":"array","items":{"type":"string"}},
                  "pendingReview":{"type":"array","items":{"type":"string"}}
                }}""";
    }

    // ---------------- 执行 ----------------

    @Override
    public AnalysisStepResult execute(AnalysisStepInput input) {
        String route = input.aiRoute() == null ? AnalysisContracts.AI_ROUTE_MODEL
                : input.aiRoute().trim().toUpperCase(Locale.ROOT);
        if (!AnalysisContracts.AI_ROUTE_MODEL.equals(route)
                && !AnalysisContracts.AI_ROUTE_RUNNER.equals(route)) {
            throw new IllegalStateException("AI 执行路由 " + input.aiRoute()
                    + " 不受支持（仅支持模型直连 MODEL / Agent Runner RUNNER）");
        }
        Settings settings = settings(input.config());
        Selection selection = selectMaterials(input, settings);
        return AnalysisContracts.AI_ROUTE_RUNNER.equals(route)
                ? runnerExecute(input, settings, selection)
                : modelExecute(input, settings, selection);
    }

    /** 模型直连（FR-13）：优先 function calling，空工具参数可进行一次纯 JSON 兼容重试。 */
    private AnalysisStepResult modelExecute(AnalysisStepInput input, Settings settings,
                                            Selection selection) {
        ModelEndpointView endpoint = resolveEndpoint(input.modelEndpointId());

        String system = systemPrompt(input, settings, true);
        String user = userPrompt(input, selection, settings);
        int estimatedInput = estimateTokens(system) + estimateTokens(user);
        if (estimatedInput > settings.maxInputTokens) {
            throw new IllegalStateException("输入约 " + estimatedInput + " tokens（已选正文 "
                    + selection.totalChars() + " 字符），超过步骤预算 "
                    + settings.maxInputTokens + " tokens；请用 sectionRefs 缩小章节范围或提高"
                    + " maxInputTokens（正文未截断）");
        }

        List<OpenAiCompatToolChat.Message> messages = List.of(
                OpenAiCompatToolChat.Message.system(system),
                OpenAiCompatToolChat.Message.user(user));
        List<OpenAiCompatToolChat.ToolDef> tools = List.of(new OpenAiCompatToolChat.ToolDef(
                TOOL_NAME, "提交结构化分析结果（summary/classification/candidates/differences/"
                + "conflicts/evidenceGaps/pendingReview）", outputSchema()));

        OpenAiCompatToolChat.Options options = new OpenAiCompatToolChat.Options(
                endpoint.baseUrl(), endpoint.apiKey(), endpoint.model(),
                endpoint.timeoutSeconds(), settings.temperature);
        OpenAiCompatToolChat.Completion initial =
                OpenAiCompatToolChat.complete(options, messages, tools);
        OpenAiCompatToolChat.Completion completion = initial;
        StructuredResult structured = structured(initial);
        int modelCalls = 1;
        int promptTokens = initial.promptTokens();
        int completionTokens = initial.completionTokens();
        if (structured == null) {
            // 部分 OpenAI 兼容端点会返回 emit_analysis 空调用。先用同一份资料改为纯 JSON 输出，
            // 明确移除 tools，避免模型继续生成空工具参数；只在首次结果不可用时增加一次调用。
            List<OpenAiCompatToolChat.Message> contentMessages = List.of(
                    OpenAiCompatToolChat.Message.system(systemPrompt(input, settings, false)),
                    OpenAiCompatToolChat.Message.user(user));
            completion = OpenAiCompatToolChat.complete(options, contentMessages, List.of());
            modelCalls++;
            promptTokens += completion.promptTokens();
            completionTokens += completion.completionTokens();
            try {
                structured = structured(completion);
            } catch (IllegalStateException e) {
                throw new IllegalStateException("模型调用 " + TOOL_NAME
                        + " 但参数为空；无工具重试也未获得结构化结果: " + e.getMessage(), e);
            }
            if (structured == null) {
                throw new IllegalStateException("模型调用 " + TOOL_NAME
                        + " 但参数为空；无工具重试仍未获得结构化结果");
            }
            structured = new StructuredResult(structured.body(), "content-retry");
        }
        Map<String, Object> body = validate(structured.body(), selection);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("route", AnalysisContracts.AI_ROUTE_MODEL);
        params.put("endpointId", endpoint.id());
        params.put("model", endpoint.model());
        params.put("temperature", settings.temperature);
        params.put("maxInputTokens", settings.maxInputTokens);
        params.put("maxOutputTokens", settings.maxTokens);
        params.put("sectionRefs", selection.primary().selected().requestedRefs());
        params.put("inputRevisionId", input.revisionId());
        params.put("inputRevisionIds", selection.revisionIds());
        params.put("inputChars", selection.totalChars());
        params.put("estimatedInputTokens", estimatedInput);
        params.put("modelCalls", modelCalls);
        params.put("promptTokens", promptTokens);
        params.put("completionTokens", completionTokens);
        params.put("finishReason", completion.finishReason());
        if (modelCalls > 1) {
            params.put("fallbackReason", "empty-tool-arguments");
            params.put("initialFinishReason", initial.finishReason());
        }
        params.put("structuredVia", structured.via());

        return new AnalysisStepResult(mapper.writeValueAsString(body), outputs(body),
                endpoint.id(), endpoint.model(), mapper.writeValueAsString(params), null);
    }

    /**
     * Agent Runner（FR-17）：授权材料内联 prompt，只读一次性会话执行；Runner 未装配/启动失败/
     * 超时即步骤失败，不自动切回模型直连。结果按正文 JSON 解析并走同一套 FR-13 校验。
     */
    private AnalysisStepResult runnerExecute(AnalysisStepInput input, Settings settings,
                                             Selection selection) {
        OneShotAgentRunner runner = runnerProvider.getIfAvailable();
        if (runner == null) {
            throw new IllegalStateException("平台未装配 Agent Runner 执行能力，RUNNER 步骤无法执行"
                    + "（不自动切回模型直连）");
        }
        String prompt = runnerPrompt(input, selection, settings);
        int estimatedInput = estimateTokens(prompt);
        if (estimatedInput > settings.maxInputTokens) {
            throw new IllegalStateException("Runner 输入约 " + estimatedInput + " tokens（已选正文 "
                    + selection.totalChars() + " 字符），超过步骤预算 "
                    + settings.maxInputTokens + " tokens；请用 sectionRefs 缩小章节范围或提高"
                    + " maxInputTokens（正文未截断）");
        }
        int timeout = Math.max(10, input.timeoutSeconds());
        OneShotAgentRunner.Result result;
        try {
            result = runner.run(prompt, timeout);
        } catch (RuntimeException e) {
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            throw new IllegalStateException("Agent Runner 执行失败（节点不可用或超时 "
                    + timeout + "s，不自动切回模型直连）: " + reason, e);
        }
        StructuredResult structured = structuredFromRunner(result.summary());
        Map<String, Object> body = validate(structured.body(), selection);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("route", AnalysisContracts.AI_ROUTE_RUNNER);
        params.put("sessionId", result.sessionId());
        params.put("timeoutSeconds", timeout);
        params.put("maxInputTokens", settings.maxInputTokens);
        params.put("sectionRefs", selection.primary().selected().requestedRefs());
        params.put("inputRevisionId", input.revisionId());
        params.put("inputRevisionIds", selection.revisionIds());
        params.put("inputChars", selection.totalChars());
        params.put("estimatedInputTokens", estimatedInput);
        params.put("structuredVia", structured.via());

        return new AnalysisStepResult(mapper.writeValueAsString(body), outputs(body),
                null, null, mapper.writeValueAsString(params), result.sessionId());
    }

    private static Map<String, Object> outputs(Map<String, Object> body) {
        Map<String, Object> outputs = new LinkedHashMap<>();
        outputs.put(AnalysisContracts.OUTPUT_SUMMARY, body.get("summary"));
        outputs.put(AnalysisContracts.OUTPUT_CLASSIFICATION, body.get("classification"));
        outputs.put(AnalysisContracts.OUTPUT_CANDIDATES, body.get("candidates"));
        outputs.put(AnalysisContracts.OUTPUT_DIFFERENCES, body.get("differences"));
        outputs.put(AnalysisContracts.OUTPUT_CONFLICTS, body.get("conflicts"));
        outputs.put(AnalysisContracts.OUTPUT_EVIDENCE_GAPS, body.get("evidenceGaps"));
        outputs.put(AnalysisContracts.OUTPUT_ANALYSIS, body);
        return outputs;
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

    /** 逐份资料选取正文：主资料可按 sectionRefs 收窄，其余资料按全文；解析失败记入待核实。 */
    private Selection selectMaterials(AnalysisStepInput input, Settings settings) {
        List<SelectedMaterial> materials = new ArrayList<>();
        List<String> parseFailures = new ArrayList<>();
        for (AnalysisStepInput.MaterialInput material : input.materials()) {
            if (material.parseError() != null && !material.parseError().isBlank()) {
                parseFailures.add("资料修订 " + material.revisionId() + " 解析失败，未能参与分析: "
                        + material.parseError());
                materials.add(new SelectedMaterial(material,
                        new SelectedText("", List.of(), List.of())));
                continue;
            }
            List<String> requested = material.revisionId().equals(input.revisionId())
                    ? sectionRefs(settings.config) : List.of();
            materials.add(new SelectedMaterial(material, selectText(material, requested)));
        }
        if (materials.isEmpty()) {
            throw new IllegalStateException("本次任务没有可分析的授权资料");
        }
        SelectedMaterial primary = materials.stream()
                .filter(m -> m.material().revisionId().equals(input.revisionId()))
                .findFirst().orElse(materials.get(0));
        if (primary.selected().text().isBlank()) {
            throw new IllegalStateException("基础解析正文为空，无法执行 AI 分析");
        }
        return new Selection(materials, primary, parseFailures);
    }

    /**
     * 章节选择：{@code requested} 为空取全文；否则按目录 start/end 精确拼接所选章节
     * （含章节标题行），引用不存在直接失败并给出可用 ref。不做静默截断。
     */
    private SelectedText selectText(AnalysisStepInput.MaterialInput material, List<String> requested) {
        String full = material.text();
        if (full == null || full.isBlank()) {
            throw new IllegalStateException("基础解析正文为空，无法执行 AI 分析");
        }
        Map<String, Map<String, Object>> byRef = new LinkedHashMap<>();
        for (Map<String, Object> section : material.outline()) {
            String ref = string(section.get("ref"));
            if (ref != null && !ref.isBlank()) {
                byRef.put(ref, section);
            }
        }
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

    private String systemPrompt(AnalysisStepInput input, Settings settings, boolean toolCalling) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是知识分析助手。基于给定的一份或多份资料生成结构化分析结果，只输出可核验的事实与结论。\n");
        if (toolCalling) {
            prompt.append("必须调用工具 ").append(TOOL_NAME).append(" 提交结果，不要输出额外解释。\n");
        } else {
            prompt.append("不要调用工具，只输出一个 JSON 对象（不要使用代码围栏，不要输出 JSON 之外的任何说明）。\n")
                    .append("输出必须严格符合以下 JSON Schema：\n")
                    .append(outputSchema()).append('\n');
        }
        prompt.append("要求：\n")
                .append("1. summary 为资料摘要；多资料时说明各自主题与关系。\n")
                .append("2. ").append(classificationCatalogPrompt())
                .append("3. candidates 为候选知识条目，每项含 title、conclusion、evidence（至少一条）；"
                        + "能确定适用条件时给出 applicability（dimension/operator/value/startValue/"
                        + "endValue/unit，dimension 限 PRODUCT/VERSION/OS/ARCH/DEPLOY/PROJECT/ENV/"
                        + "SOURCE_VERSION/TARGET_VERSION/TEST_CONDITION/SPEC/LICENSE/AUDIENCE/DEPENDENCY，"
                        + "operator 取 EQ/IN/RANGE/ALL/UNKNOWN），不确定置 needsVerification=true。\n")
                .append("4. differences 汇总版本或环境差异（type 取 VERSION/ENVIRONMENT/OTHER）；"
                        + "conflicts 汇总同一条件下的冲突（不要与版本/环境差异混淆）。\n")
                .append("5. evidenceGaps 列出缺证、解析失败或版本未知的点；这些内容同时放入 pendingReview，"
                        + "不要编造证据。\n")
                .append("6. 每条 evidence：revisionId 只能取自下方授权的资料修订（")
                .append(String.join(", ", input.materials().stream()
                        .map(AnalysisStepInput.MaterialInput::revisionId).toList()))
                .append("）；revisionId 只填修订 ID 本身（不含角色等说明）；"
                        + "locatorType 只填 SECTION/PAGE/CELL/LINE 之一（目录引用一律 SECTION）；"
                        + "locator 只填目录 ref 本身（如 L3，不含标题文字），必须取自该资料列出的目录引用；quote 为正文原文片段，不得改写。\n");
        if (settings.maxTokens != null) {
            prompt.append("7. 输出 JSON 控制在约 ").append(settings.maxTokens).append(" tokens 以内。\n");
        }
        return prompt.toString();
    }

    /**
     * 分类建议约束：FR-15 落库只认平台字典编码（未知编码静默丢弃），因此提示词必须给出
     * 启用中的编码清单并要求原样输出；字典不可用（如单元测试桩）时退回自由文本口径。
     */
    String classificationCatalogPrompt() {
        List<KnowledgeBusinessDomainEntity> domainRows = safeActiveDomains();
        List<KnowledgeContentTypeEntity> typeRows = safeActiveContentTypes();
        if (domainRows == null || typeRows == null || domainRows.isEmpty() || typeRows.isEmpty()) {
            return "classification 给出 businessDomains 与 contentTypes 建议（字符串数组）。\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("classification 给出 businessDomains 与 contentTypes 建议（字符串数组）。\n")
                .append("businessDomains 只能从以下业务领域编码中选取（原样输出编码，不要输出中文名称、"
                        + "不要自编编码，确实没有合适的留空数组）：");
        for (KnowledgeBusinessDomainEntity row : domainRows) {
            sb.append(row.getCode()).append('(').append(row.getName()).append(") ");
        }
        sb.append("\ncontentTypes 只能从以下内容类型编码中选取（同样原样输出编码）：");
        for (KnowledgeContentTypeEntity row : typeRows) {
            sb.append(row.getCode()).append('(').append(row.getName()).append(") ");
        }
        sb.append('\n');
        return sb.toString();
    }

    private List<KnowledgeBusinessDomainEntity> safeActiveDomains() {
        try {
            return businessDomains.findByStatusOrderBySortNoAsc(KnowledgeBusinessDomainEntity.STATUS_ACTIVE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private List<KnowledgeContentTypeEntity> safeActiveContentTypes() {
        try {
            return contentTypes.findByStatusOrderBySortNoAsc(KnowledgeContentTypeEntity.STATUS_ACTIVE);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String userPrompt(AnalysisStepInput input, Selection selection, Settings settings) {
        StringBuilder prompt = new StringBuilder();
        boolean first = true;
        for (SelectedMaterial selected : selection.materials()) {
            AnalysisStepInput.MaterialInput material = selected.material();
            if (!first) {
                prompt.append('\n');
            }
            first = false;
            prompt.append("资料修订：").append(material.revisionId()).append('\n')
                    .append("角色：")
                    .append(material.revisionId().equals(input.revisionId()) ? "主资料" : "协同资料")
                    .append('\n')
                    .append("标题：").append(material.title() == null ? "" : material.title()).append('\n')
                    .append("格式：").append(material.format() == null ? "" : material.format()).append('\n');
            if (!material.staticFields().isEmpty()) {
                prompt.append("静态字段：").append(mapper.writeValueAsString(material.staticFields()))
                        .append('\n');
            }
            if (material.parseError() != null && !material.parseError().isBlank()) {
                prompt.append("解析状态：失败（").append(material.parseError())
                        .append("）；该资料仅作为待核实对象，不要引用其正文。\n");
                continue;
            }
            prompt.append("目录引用：\n");
            for (Map<String, Object> section : material.outline()) {
                String ref = string(section.get("ref"));
                if (ref == null) {
                    continue;
                }
                prompt.append("- ").append(ref).append(' ')
                        .append(string(section.get("label")) == null ? "" : string(section.get("label")))
                        .append('\n');
            }
            prompt.append("正文（").append(selected.selected().text().length()).append(" 字符）：\n<<<\n")
                    .append(selected.selected().text()).append("\n>>>\n");
        }
        if (settings.prompt != null) {
            prompt.append("\n附加要求：").append(settings.prompt).append('\n');
        }
        return prompt.toString();
    }

    /**
     * Runner 提示词：会话端只读（plan），不假设可调用工具，因此把输出 Schema 与规则直接写进
     * prompt，要求正文只输出一个 JSON 对象；资料部分复用模型直连的用户提示词（同样的章节选择
     * 与预算口径）。
     */
    private String runnerPrompt(AnalysisStepInput input, Selection selection, Settings settings) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("你是知识分析助手，以只读方式一次性执行（plan）：不要读写任何文件、不要调用工具，")
                .append("只依据下方给定资料完成分析。\n")
                .append("只输出一个 JSON 对象（不要使用代码围栏，不要输出 JSON 之外的任何说明）。\n")
                .append("输出必须严格符合以下 JSON Schema：\n")
                .append(outputSchema()).append('\n')
                .append("要求：\n")
                .append("1. summary 为资料摘要；多资料时说明各自主题与关系。\n")
                .append("2. ").append(classificationCatalogPrompt())
                .append("3. candidates 为候选知识条目，每项含 title、conclusion、evidence（至少一条）；"
                        + "能确定适用条件时给出 applicability（dimension/operator/value/startValue/"
                        + "endValue/unit，dimension 限 PRODUCT/VERSION/OS/ARCH/DEPLOY/PROJECT/ENV/"
                        + "SOURCE_VERSION/TARGET_VERSION/TEST_CONDITION/SPEC/LICENSE/AUDIENCE/DEPENDENCY，"
                        + "operator 取 EQ/IN/RANGE/ALL/UNKNOWN），不确定置 needsVerification=true。\n")
                .append("4. differences 汇总版本或环境差异（type 取 VERSION/ENVIRONMENT/OTHER）；"
                        + "conflicts 汇总同一条件下的冲突（不要与版本/环境差异混淆）。\n")
                .append("5. evidenceGaps 列出缺证、解析失败或版本未知的点；这些内容同时放入 pendingReview，"
                        + "不要编造证据。\n")
                .append("6. 每条 evidence：revisionId 只能取自下方授权的资料修订（")
                .append(String.join(", ", input.materials().stream()
                        .map(AnalysisStepInput.MaterialInput::revisionId).toList()))
                .append("）；revisionId 只填修订 ID 本身（不含角色等说明）；"
                        + "locator 只填目录 ref 本身（如 L3，不含标题文字），必须取自该资料列出的目录引用；quote 为正文原文片段，不得改写。\n")
                .append("7. 输出必须可被 JSON.parse 直接解析，字符串使用双引号，不得含注释。\n");
        if (settings.maxTokens != null) {
            prompt.append("8. 输出 JSON 控制在约 ").append(settings.maxTokens).append(" tokens 以内。\n");
        }
        prompt.append('\n').append(userPrompt(input, selection, settings));
        return prompt.toString();
    }

    // ---------------- 结构化结果 ----------------

    /** Runner 正文：剥离围栏后取 JSON 对象（容忍前后少量说明文字）。 */
    private StructuredResult structuredFromRunner(String summary) {
        String content = stripFences(summary);
        if (content.isBlank()) {
            throw new IllegalStateException("Agent Runner 未返回分析结果正文");
        }
        String json = jsonObject(content);
        try {
            Map<String, Object> parsed = mapper.readValue(json, new TypeReference<>() {
            });
            if (parsed == null) {
                throw new IllegalStateException("Agent Runner 返回的结构化结果不是 JSON 对象");
            }
            return new StructuredResult(parsed, "runner-content");
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException) {
                throw e;
            }
            throw new IllegalStateException("Agent Runner 返回正文不是合法 JSON 对象: " + clip(content));
        }
    }

    private static String jsonObject(String content) {
        if (content.startsWith("{") && content.endsWith("}")) {
            return content;
        }
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        return start >= 0 && end > start ? content.substring(start, end + 1) : content;
    }

    /**
     * 优先取工具调用参数；模型不支持工具时回落正文 JSON。目标工具参数为空且正文不可用时返回
     * {@code null}，由模型直连流程改用无 tools 提示重试一次；其他异常仍立即失败。
     */
    private StructuredResult structured(OpenAiCompatToolChat.Completion completion) {
        if (completion.hasToolCalls()) {
            for (ToolCall call : completion.toolCalls()) {
                if (TOOL_NAME.equals(call.name())) {
                    if (call.args() == null || call.args().isEmpty()) {
                        return structuredFromContent(completion.content(), true);
                    }
                    return new StructuredResult(call.args(), "tool");
                }
            }
            throw new IllegalStateException("模型返回了工具调用，但不是 " + TOOL_NAME
                    + "（实际: " + completion.toolCalls().stream().map(ToolCall::name).toList() + "）");
        }
        return structuredFromContent(completion.content(), false);
    }

    /** 正文 JSON 兼容入口；optional 用于空工具参数场景，正文不可用则交由上层无工具重试。 */
    private StructuredResult structuredFromContent(String rawContent, boolean optional) {
        String content = stripFences(rawContent);
        if (content.isBlank()) {
            if (optional) {
                return null;
            }
            throw new IllegalStateException("模型未返回结构化结果（既未调用 " + TOOL_NAME + "，正文也为空）");
        }
        try {
            Map<String, Object> parsed = mapper.readValue(jsonObject(content), new TypeReference<>() {
            });
            if (parsed == null) {
                throw new IllegalStateException("模型返回的结构化结果不是 JSON 对象");
            }
            return new StructuredResult(parsed, "content");
        } catch (RuntimeException e) {
            if (optional) {
                return null;
            }
            if (e instanceof IllegalStateException) {
                throw e;
            }
            throw new IllegalStateException("模型未调用 " + TOOL_NAME
                    + "，正文也不是合法 JSON 对象: " + clip(content));
        }
    }

    /** 校验并规范化结构化结果：形状、证据归属（授权范围）与目录引用存在性。 */
    private Map<String, Object> validate(Map<String, Object> raw, Selection selection) {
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

        List<String> pendingReview = new ArrayList<>(stringList(raw.get("pendingReview"), "pendingReview"));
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
                candidates.add(candidate(index, candidate, selection, pendingReview));
            }
        }
        out.put("candidates", candidates);

        out.put("differences", findings(raw.get("differences"), "differences", selection, true));
        out.put("conflicts", findings(raw.get("conflicts"), "conflicts", selection, false));

        List<String> evidenceGaps = stringList(raw.get("evidenceGaps"), "evidenceGaps");
        out.put("evidenceGaps", evidenceGaps);

        for (String failure : selection.parseFailures()) {
            evidenceGaps.add(failure);
            pendingReview.add(failure);
        }
        out.put("evidenceGaps", List.copyOf(new LinkedHashSet<>(evidenceGaps)));
        out.put("pendingReview", List.copyOf(new LinkedHashSet<>(pendingReview)));
        return out;
    }

    private Map<String, Object> candidate(int index, Map<?, ?> raw, Selection selection,
                                          List<String> pendingReview) {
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
        List<Map<String, Object>> evidence = evidenceList(where + ".evidence", evidenceList, selection);
        List<String> dropped = new ArrayList<>();
        List<Map<String, Object>> applicability = applicability(where + ".applicability",
                raw.get("applicability"), dropped);
        if (!dropped.isEmpty()) {
            // 模型自造维度（194 实测 INSTALLTYPE）：丢弃该行并转人工，不整轮判死也不入库炸 400
            pendingReview.add("候选「" + title + "」适用性维度超出平台集合，已丢弃待人工确认: "
                    + String.join("; ", dropped));
        }
        boolean needsVerification = Boolean.TRUE.equals(raw.get("needsVerification"))
                || !selection.parseFailures().isEmpty()
                || !dropped.isEmpty()
                || applicability.stream().anyMatch(row ->
                        "VERSION".equals(row.get("dimension")) && "UNKNOWN".equals(row.get("operator")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", title);
        out.put("conclusion", conclusion);
        out.put("applicability", applicability);
        out.put("needsVerification", needsVerification);
        out.put("evidence", evidence);
        return out;
    }

    /** 差异/冲突：描述必填，证据可选但给出时必须通过授权与引用校验。 */
    private List<Map<String, Object>> findings(Object rawValue, String where, Selection selection,
                                               boolean typed) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rawValue == null) {
            return out;
        }
        if (!(rawValue instanceof List<?> list)) {
            throw new IllegalStateException("结构化结果 " + where + " 必须是数组");
        }
        int index = 0;
        for (Object value : list) {
            index++;
            if (!(value instanceof Map<?, ?> entry)) {
                throw new IllegalStateException(where + "[" + index + "] 必须是对象");
            }
            String description = text(entry.get("description"));
            if (description == null) {
                throw new IllegalStateException(where + "[" + index + "].description 不能为空");
            }
            Map<String, Object> row = new LinkedHashMap<>();
            if (typed) {
                String type = text(entry.get("type"));
                type = type == null ? "OTHER" : type.toUpperCase(Locale.ROOT);
                if (!DIFFERENCE_TYPES.contains(type)) {
                    throw new IllegalStateException(where + "[" + index + "].type 仅支持 "
                            + "VERSION/ENVIRONMENT/OTHER: " + type);
                }
                row.put("type", type);
            }
            row.put("description", description);
            row.put("needsVerification", Boolean.TRUE.equals(entry.get("needsVerification"))
                    || !selection.parseFailures().isEmpty());
            row.put("evidence", evidenceOptional(where + "[" + index + "].evidence",
                    entry.get("evidence"), selection));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> applicability(String where, Object rawValue, List<String> dropped) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rawValue == null) {
            return out;
        }
        if (!(rawValue instanceof List<?> list)) {
            throw new IllegalStateException("结构化结果 " + where + " 必须是数组");
        }
        int index = 0;
        for (Object value : list) {
            index++;
            if (!(value instanceof Map<?, ?> entry)) {
                throw new IllegalStateException(where + "[" + index + "] 必须是对象");
            }
            String dimension = text(entry.get("dimension"));
            if (dimension == null) {
                throw new IllegalStateException(where + "[" + index + "].dimension 不能为空");
            }
            dimension = dimension.toUpperCase(Locale.ROOT);
            if (!KnowledgeItemApplicabilityEntity.KNOWN_DIMENSIONS.contains(dimension)) {
                dropped.add(dimension + "(" + text(entry.get("operator")) + " "
                        + text(entry.get("value")) + ")");
                continue;
            }
            String operator = text(entry.get("operator"));
            operator = operator == null ? "EQ" : operator.toUpperCase(Locale.ROOT);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("dimension", dimension);
            row.put("operator", operator);
            row.put("value", text(entry.get("value")));
            row.put("startValue", text(entry.get("startValue")));
            row.put("endValue", text(entry.get("endValue")));
            row.put("unit", text(entry.get("unit")));
            out.add(row);
        }
        return out;
    }

    private List<Map<String, Object>> evidenceList(String where, List<?> values, Selection selection) {
        List<Map<String, Object>> evidence = new ArrayList<>();
        int index = 0;
        for (Object value : values) {
            index++;
            if (!(value instanceof Map<?, ?> item)) {
                throw new IllegalStateException(where + "[" + index + "] 必须是对象");
            }
            evidence.add(evidence(where + "[" + index + "]", item, selection));
        }
        return evidence;
    }

    private List<Map<String, Object>> evidenceOptional(String where, Object rawValue, Selection selection) {
        if (rawValue == null) {
            return List.of();
        }
        if (!(rawValue instanceof List<?> list)) {
            throw new IllegalStateException("结构化结果 " + where + " 必须是数组");
        }
        return evidenceList(where, list, selection);
    }

    private Map<String, Object> evidence(String where, Map<?, ?> raw, Selection selection) {
        String revisionId = text(raw.get("revisionId"));
        if (revisionId == null) {
            throw new IllegalStateException(where + ".revisionId 不能为空");
        }
        List<String> knownRefs = selection.refsByRevision().get(revisionId);
        if (knownRefs == null) {
            throw new IllegalStateException(where + ".revisionId 超出本次任务授权范围: " + revisionId
                    + "（本次授权修订 " + String.join(", ", selection.revisionIds()) + "）");
        }
        String locator = text(raw.get("locator"));
        if (locator == null) {
            throw new IllegalStateException(where + ".locator 不能为空");
        }
        if (!knownRefs.isEmpty() && !knownRefs.contains(locator)) {
            // 提示词按「ref 标题」行列目录，模型易整行抄作 locator（如「L3 适用范围」）：
            // 首个空白分隔 token 命中已知 ref 时归一化取 ref 本身，其余仍按无效引用失败。
            String head = locator.split("\\s+", 2)[0];
            if (knownRefs.contains(head)) {
                locator = head;
            } else {
                throw new IllegalStateException(where + ".locator 引用了不存在的章节: " + locator
                        + "（可用: " + String.join(", ", knownRefs) + "）");
            }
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
            // locator 已通过目录 ref 校验时，证据语义上就是指向章节：模型常自造
            // HEADING/TITLE 等类型词（194 实测），归一化为 SECTION 而非整轮判死。
            if (!knownRefs.isEmpty() && knownRefs.contains(locator)) {
                locatorType = "SECTION";
            } else {
                throw new IllegalStateException(where + ".locatorType 仅支持 SECTION/PAGE/CELL/LINE: "
                        + locatorType);
            }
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
        return new Settings(maxInput, maxOutput, temperature, prompt, values);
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
            return new ArrayList<>();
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

    private record Settings(int maxInputTokens, Integer maxTokens, double temperature, String prompt,
                            Map<String, String> config) {
    }

    private record SelectedText(String text, List<String> requestedRefs, List<String> outlineRefs) {
    }

    private record SelectedMaterial(AnalysisStepInput.MaterialInput material, SelectedText selected) {
    }

    private record Selection(List<SelectedMaterial> materials, SelectedMaterial primary,
                             List<String> parseFailures) {

        List<String> revisionIds() {
            return materials.stream().map(m -> m.material().revisionId()).toList();
        }

        int totalChars() {
            return materials.stream().mapToInt(m -> m.selected().text().length()).sum();
        }

        /** 每份资料的证据引用白名单；解析失败或没有目录的资料不限制 locator（为空）。 */
        Map<String, List<String>> refsByRevision() {
            Map<String, List<String>> refs = new LinkedHashMap<>();
            for (SelectedMaterial selected : materials) {
                refs.put(selected.material().revisionId(), selected.selected().outlineRefs());
            }
            return refs;
        }
    }

    private record StructuredResult(Map<String, Object> body, String via) {
    }
}
