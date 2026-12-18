package com.devmind.knowledge.plugin;

import com.devmind.common.agent.OneShotAgentRunner;
import com.devmind.common.agent.tool.ToolCall;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.common.model.OpenAiCompatToolChat;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

/**
 * AiSummaryPlugin（CAP-119 FR-13）：端点解析不回落、章节选择精确取文、Token 预算不截断、
 * 结构化结果校验（形状/授权范围/引用存在性）与调用参数落库。
 *
 * <p>{@link OpenAiCompatToolChat#complete} 为静态方法，成功路径用 mockStatic 拦截，不发网络。</p>
 */
class AiSummaryPluginTest {

    private static final String TEXT = "# 总览\n\nALPHA 正文。\n\n"
            + "# 配置\n\nBETA 正文。\n\n"
            + "# 附录\n\nGAMMA 正文。\n";

    private final ObjectMapper mapper = new ObjectMapper();

    // ---------------- 静态工具 ----------------

    @Test
    void sectionRefsAcceptsChineseSeparators() {
        assertEquals(List.of("L1", "L2", "L3"),
                AiSummaryPlugin.sectionRefs(Map.of("sectionRefs", "L1，L2、L3")));
        assertEquals(List.of(), AiSummaryPlugin.sectionRefs(Map.of()));
    }

    @Test
    void estimateTokensCountsCjkHigherThanAscii() {
        assertEquals(4, AiSummaryPlugin.estimateTokens("四个中文"));
        assertEquals(1, AiSummaryPlugin.estimateTokens("abcd"));
        assertEquals(0, AiSummaryPlugin.estimateTokens(""));
    }

    // ---------------- 端点解析 ----------------

    @Test
    void defaultEndpointMissingFailsWithoutFallback() {
        AiSummaryPlugin plugin = plugin(mock(ModelEndpointProvider.class));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(null, Map.of())));
        assertTrue(error.getMessage().contains("未配置默认对话模型端点"));
    }

    @Test
    void specifiedEndpointDisabledFailsInsteadOfUsingDefault() {
        ModelEndpointProvider spi = mock(ModelEndpointProvider.class);
        when(spi.activeEndpoint(99L)).thenReturn(Optional.empty());
        when(spi.defaultEndpoint(ModelEndpointView.KIND_CHAT))
                .thenReturn(Optional.of(chatEndpoint(1L)));
        AiSummaryPlugin plugin = plugin(spi);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(99L, Map.of())));
        assertTrue(error.getMessage().contains("步骤指定的模型端点不存在或已停用: 99"));
    }

    @Test
    void mockEndpointIsRejected() {
        ModelEndpointView endpoint = new ModelEndpointView(2L, ModelEndpointView.KIND_CHAT,
                ModelEndpointView.PROVIDER_MOCK, "假端点", null, null, "fake", null, 5, 0, null, null);
        AiSummaryPlugin plugin = plugin(providerWith(endpoint));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(2L, Map.of())));
        assertTrue(error.getMessage().contains("mock 假端点"));
    }

    @Test
    void nonChatEndpointIsRejected() {
        ModelEndpointView endpoint = new ModelEndpointView(3L, ModelEndpointView.KIND_DECISION,
                ModelEndpointView.PROVIDER_OPENAI, "决策端点", "http://127.0.0.1:9", null, "d",
                null, 5, 0, null, null);
        AiSummaryPlugin plugin = plugin(providerWith(endpoint));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(3L, Map.of())));
        assertTrue(error.getMessage().contains("不是对话端点"));
    }

    // ---------------- 输入选择与预算 ----------------

    @Test
    void missingSectionRefListsAvailableRefs() {
        AiSummaryPlugin plugin = plugin(providerWith(chatEndpoint(1L)));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(1L, Map.of("sectionRefs", "L99"))));
        assertTrue(error.getMessage().contains("引用了不存在的章节: L99"));
        assertTrue(error.getMessage().contains("L1, L5, L9"));
    }

    @Test
    void overBudgetFailsWithoutTruncating() {
        AiSummaryPlugin plugin = plugin(providerWith(chatEndpoint(1L)));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(input(1L, Map.of("maxInputTokens", "10"))));
        assertTrue(error.getMessage().contains("超过步骤预算 10 tokens"));
        assertTrue(error.getMessage().contains("正文未截断"));
    }

    // ---------------- 结构化结果 ----------------

    @Test
    void successUsesToolResultAndRecordsCallParams() {
        OpenAiCompatToolChat.Completion completion = new OpenAiCompatToolChat.Completion(
                "", List.of(new ToolCall("call_1", AiSummaryPlugin.TOOL_NAME, reply("L1"))),
                "tool_calls", 11, 7, 18);
        ArgumentCaptor<List<OpenAiCompatToolChat.Message>> messages = messagesCaptor();
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completion);
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(input(1L, Map.of("maxTokens", "800")));

            assertEquals(1L, result.aiEndpointId());
            assertEquals("fake-chat", result.aiModel());
            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals(1, ((Number) params.get("endpointId")).intValue());
            assertEquals("tool", params.get("structuredVia"));
            assertEquals("tool_calls", params.get("finishReason"));
            assertEquals(List.of(), params.get("sectionRefs"));
            assertEquals(11, ((Number) params.get("promptTokens")).intValue());
            assertEquals(7, ((Number) params.get("completionTokens")).intValue());

            assertEquals("资料摘要", result.outputs().get(AnalysisContracts.OUTPUT_SUMMARY));
            assertTrue(result.outputs().containsKey(AnalysisContracts.OUTPUT_CANDIDATES));
            assertTrue(result.outputs().containsKey(AnalysisContracts.OUTPUT_ANALYSIS));
            assertTrue(result.body().contains("\"summary\":\"资料摘要\""));

            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), messages.capture(), anyList()));
        }
        List<OpenAiCompatToolChat.Message> sent = messages.getValue();
        assertEquals(2, sent.size());
        assertEquals("system", sent.get(0).role());
        assertTrue(sent.get(0).content().contains(AiSummaryPlugin.TOOL_NAME));
        assertTrue(sent.get(1).content().contains("资料修订：rev-1"));
        assertTrue(sent.get(1).content().contains("- L1 总览"));
        assertTrue(sent.get(1).content().contains("ALPHA 正文。"));
    }

    @Test
    void sectionSelectionSlicesOnlyRequestedOutlineSection() {
        OpenAiCompatToolChat.Completion completion = new OpenAiCompatToolChat.Completion(
                "", List.of(new ToolCall("call_1", AiSummaryPlugin.TOOL_NAME, reply("L5"))),
                "tool_calls", 1, 1, 2);
        ArgumentCaptor<List<OpenAiCompatToolChat.Message>> messages = messagesCaptor();
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completion);
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(input(1L, Map.of("sectionRefs", "L5")));

            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals(List.of("L5"), params.get("sectionRefs"));
            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), messages.capture(), anyList()));
            String user = messages.getValue().get(1).content();
            assertTrue(user.contains("[L5] 配置"));
            assertTrue(user.contains("BETA 正文。"));
            assertFalse(user.contains("ALPHA 正文。"));
            assertFalse(user.contains("GAMMA 正文。"));
        }
    }

    @Test
    void evidenceRevisionOutsideTaskIsRejected() {
        Map<String, Object> reply = reply("L1");
        evidence(reply).put("revisionId", "rev-other");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> executeWithCompletion(input(1L, Map.of()), completionWith(reply)));
        assertTrue(error.getMessage().contains("超出本次任务授权范围"));
    }

    @Test
    void evidenceLocatorNotInOutlineIsRejected() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> executeWithCompletion(input(1L, Map.of()), completionWith(reply("L999"))));
        assertTrue(error.getMessage().contains("locator 引用了不存在的章节: L999"));
    }

    @Test
    void evidenceLocatorWithLabelSuffixIsNormalizedToRef() {
        // 提示词按「ref 标题」列目录，模型常整行抄回（194 实测「L3 适用范围」）：命中已知 ref 归一化
        AnalysisStepResult result = executeWithCompletion(input(1L, Map.of()),
                completionWith(reply("L5 配置")));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) result.outputs()
                .get(AnalysisContracts.OUTPUT_CANDIDATES);
        Map<String, Object> evidence = ((List<Map<String, Object>>) candidates.get(0)
                .get("evidence")).get(0);
        assertEquals("L5", evidence.get("locator"));
    }

    @Test
    void evidenceLocatorTypeSynonymIsNormalizedToSection() {
        // 模型常自造 HEADING/TITLE 等类型词（194 实测 HEADING）：locator 已命中目录 ref 时归一化 SECTION
        Map<String, Object> reply = reply("L5");
        evidence(reply).put("locatorType", "HEADING");
        AnalysisStepResult result = executeWithCompletion(input(1L, Map.of()),
                completionWith(reply));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) result.outputs()
                .get(AnalysisContracts.OUTPUT_CANDIDATES);
        Map<String, Object> evidence = ((List<Map<String, Object>>) candidates.get(0)
                .get("evidence")).get(0);
        assertEquals("SECTION", evidence.get("locatorType"));
    }

    @Test
    void unknownApplicabilityDimensionIsDroppedToPendingReview() {
        // 模型自造维度（194 实测 INSTALLTYPE）：丢弃该行 + needsVerification + pendingReview，不整轮判死
        Map<String, Object> reply = reply("L1");
        candidate(reply).put("applicability", List.of(
                Map.of("dimension", "VERSION", "operator", "EQ", "value", "3.2"),
                Map.of("dimension", "INSTALLTYPE", "operator", "EQ", "value", "全新安装")));
        AnalysisStepResult result = executeWithCompletion(input(1L, Map.of()),
                completionWith(reply));
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) result.outputs()
                .get(AnalysisContracts.OUTPUT_CANDIDATES);
        Map<String, Object> candidate = candidates.get(0);
        List<Map<String, Object>> applicability = (List<Map<String, Object>>) candidate.get("applicability");
        assertEquals(1, applicability.size());
        assertEquals("VERSION", applicability.get(0).get("dimension"));
        assertEquals(Boolean.TRUE, candidate.get("needsVerification"));
        Map<String, Object> analysis = (Map<String, Object>) result.outputs()
                .get(AnalysisContracts.OUTPUT_ANALYSIS);
        List<String> pending = (List<String>) analysis.get("pendingReview");
        assertTrue(pending.stream().anyMatch(note -> note.contains("INSTALLTYPE")),
                "pendingReview 要登记被丢弃的维度: " + pending);
    }

    @Test
    void candidateWithoutEvidenceIsRejected() {
        Map<String, Object> reply = reply("L1");
        candidate(reply).remove("evidence");
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> executeWithCompletion(input(1L, Map.of()), completionWith(reply)));
        assertTrue(error.getMessage().contains("evidence 至少需要一条"));
    }

    @Test
    void emptyToolArgumentsUseValidContentJsonWithoutRetry() {
        String json = mapper.writeValueAsString(reply("L1"));
        OpenAiCompatToolChat.Completion completion = new OpenAiCompatToolChat.Completion(
                "```json\n" + json + "\n```",
                List.of(new ToolCall("call_empty", AiSummaryPlugin.TOOL_NAME, Map.of())),
                "tool_calls", 2, 3, 5);
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completion);
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(input(1L, Map.of()));
            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals("content", params.get("structuredVia"));
            assertEquals(1, ((Number) params.get("modelCalls")).intValue());
            assertEquals("资料摘要", result.outputs().get(AnalysisContracts.OUTPUT_SUMMARY));
            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()));
        }
    }

    @Test
    void emptyToolArgumentsAndBlankContentRetryOnceWithoutTools() {
        OpenAiCompatToolChat.Completion emptyTool = new OpenAiCompatToolChat.Completion(
                "", List.of(new ToolCall("call_empty", AiSummaryPlugin.TOOL_NAME, Map.of())),
                "tool_calls", 11, 0, 11);
        OpenAiCompatToolChat.Completion content = new OpenAiCompatToolChat.Completion(
                mapper.writeValueAsString(reply("L1")), List.of(), "stop", 13, 7, 20);
        ArgumentCaptor<List<OpenAiCompatToolChat.Message>> messages = messagesCaptor();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OpenAiCompatToolChat.ToolDef>> tools =
                ArgumentCaptor.forClass((Class<List<OpenAiCompatToolChat.ToolDef>>) (Class<?>) List.class);
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(emptyTool, content);
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(input(1L, Map.of()));

            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals("content-retry", params.get("structuredVia"));
            assertEquals("empty-tool-arguments", params.get("fallbackReason"));
            assertEquals("tool_calls", params.get("initialFinishReason"));
            assertEquals("stop", params.get("finishReason"));
            assertEquals(2, ((Number) params.get("modelCalls")).intValue());
            assertEquals(24, ((Number) params.get("promptTokens")).intValue());
            assertEquals(7, ((Number) params.get("completionTokens")).intValue());
            assertEquals("资料摘要", result.outputs().get(AnalysisContracts.OUTPUT_SUMMARY));

            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), messages.capture(), tools.capture()),
                    org.mockito.Mockito.times(2));
        }
        assertTrue(tools.getAllValues().get(1).isEmpty());
        String retrySystem = messages.getAllValues().get(1).get(0).content();
        assertTrue(retrySystem.contains("不要调用工具，只输出一个 JSON 对象"));
        assertTrue(retrySystem.contains("JSON Schema"));
        assertFalse(retrySystem.contains("必须调用工具"));
    }

    @Test
    void contentJsonFallbackWhenModelDoesNotUseTools() {
        String json = mapper.writeValueAsString(reply("L1"));
        OpenAiCompatToolChat.Completion completion = new OpenAiCompatToolChat.Completion(
                "```json\n" + json + "\n```", List.of(), "stop", 2, 3, 5);
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completion);
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(input(1L, Map.of()));
            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals("content", params.get("structuredVia"));
            assertEquals("资料摘要", result.outputs().get(AnalysisContracts.OUTPUT_SUMMARY));
        }
    }

    @Test
    void multiMaterialPromptIncludesAllAuthorizedRevisions() {
        ArgumentCaptor<List<OpenAiCompatToolChat.Message>> messages = messagesCaptor();
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completionWith(reply("L1")));
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)))
                    .execute(multiInput(Map.of()));

            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals(List.of("rev-1", "rev-2"), params.get("inputRevisionIds"));
            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), messages.capture(), anyList()));
        }
        String user = messages.getValue().get(1).content();
        assertTrue(user.contains("资料修订：rev-1\n角色：主资料"));
        assertTrue(user.contains("资料修订：rev-2\n角色：协同资料"));
        assertTrue(user.contains("SECOND 正文。"));
    }

    @Test
    void secondaryParseFailureBecomesEvidenceGapAndMarksCandidatesForReview() {
        AnalysisStepResult result = executeWithCompletion(parseFailureInput(Map.of()),
                completionWith(reply("L1")));

        Map<String, Object> analysis = map(result.outputs().get(AnalysisContracts.OUTPUT_ANALYSIS));
        List<?> gaps = (List<?>) analysis.get("evidenceGaps");
        assertTrue(gaps.stream().anyMatch(g -> String.valueOf(g).contains("解析失败")));
        List<?> pending = (List<?>) analysis.get("pendingReview");
        assertTrue(pending.stream().anyMatch(g -> String.valueOf(g).contains("rev-2")));
        Map<String, Object> candidate = map(((List<?>) analysis.get("candidates")).get(0));
        assertEquals(true, candidate.get("needsVerification"));
    }

    @Test
    void evidenceMayPointAtSecondaryAuthorizedRevision() {
        Map<String, Object> reply = reply("L1");
        evidence(reply).put("revisionId", "rev-2");
        evidence(reply).put("locator", "S1");
        evidence(reply).put("quote", "SECOND 正文。");

        AnalysisStepResult result = executeWithCompletion(multiInput(Map.of()),
                completionWith(reply));

        Map<String, Object> analysis = map(result.outputs().get(AnalysisContracts.OUTPUT_ANALYSIS));
        List<?> candidates = (List<?>) analysis.get("candidates");
        assertEquals(1, candidates.size());
    }

    @Test
    void differencesAndConflictsAreSeparatedAndTyped() {
        Map<String, Object> reply = reply("L1");
        reply.put("differences", List.of(new LinkedHashMap<>(Map.of(
                "type", "version", "description", "v1 与 v2 参数不同"))));
        reply.put("conflicts", List.of(new LinkedHashMap<>(Map.of(
                "description", "同条件下参数冲突"))));

        AnalysisStepResult result = executeWithCompletion(input(1L, Map.of()),
                completionWith(reply));

        List<?> differences = (List<?>) result.outputs().get(AnalysisContracts.OUTPUT_DIFFERENCES);
        assertEquals(1, differences.size());
        assertEquals("VERSION", map(differences.get(0)).get("type"));
        List<?> conflicts = (List<?>) result.outputs().get(AnalysisContracts.OUTPUT_CONFLICTS);
        assertEquals(1, conflicts.size());
        assertEquals("同条件下参数冲突", map(conflicts.get(0)).get("description"));
    }

    // ---------------- FR-17 Runner 后端 ----------------

    @Test
    void runnerRouteWithoutRunnerCapabilityFailsWithoutFallback() {
        AiSummaryPlugin plugin = plugin(providerWith(chatEndpoint(1L)), null);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin.execute(runnerInput(Map.of())));
        assertTrue(error.getMessage().contains("未装配 Agent Runner 执行能力"));
    }

    @Test
    void runnerRouteRecordsSessionAndParsesJsonBody() {
        OneShotAgentRunner runner = mock(OneShotAgentRunner.class);
        String json = "说明文字\n```json\n" + mapper.writeValueAsString(reply("L5")) + "\n```";
        when(runner.run(any(), anyInt()))
                .thenReturn(new OneShotAgentRunner.Result("sess-1", json));
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            AnalysisStepResult result = plugin(providerWith(chatEndpoint(1L)), runner)
                    .execute(runnerInput(Map.of("sectionRefs", "L5", "maxTokens", "800")));

            assertEquals("sess-1", result.aiSessionId());
            assertEquals(null, result.aiEndpointId());
            assertEquals(null, result.aiModel());
            Map<String, Object> params = mapper.readValue(result.aiParams(), new TypeReference<>() {
            });
            assertEquals(AnalysisContracts.AI_ROUTE_RUNNER, params.get("route"));
            assertEquals("sess-1", params.get("sessionId"));
            assertEquals(300, ((Number) params.get("timeoutSeconds")).intValue());
            assertEquals("runner-content", params.get("structuredVia"));
            assertEquals(List.of("L5"), params.get("sectionRefs"));
            assertEquals("资料摘要", result.outputs().get(AnalysisContracts.OUTPUT_SUMMARY));
            assertTrue(result.body().contains("\"summary\":\"资料摘要\""));
            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()), never());
        }
    }

    @Test
    void runnerFailureFailsStepInsteadOfFallingBackToModel() {
        OneShotAgentRunner runner = mock(OneShotAgentRunner.class);
        when(runner.run(any(), anyInt()))
                .thenThrow(new IllegalStateException("节点离线"));
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> plugin(providerWith(chatEndpoint(1L)), runner)
                            .execute(runnerInput(Map.of())));
            assertTrue(error.getMessage().contains("不自动切回模型直连"));
            assertTrue(error.getMessage().contains("节点离线"));
            mocked.verify(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()), never());
        }
    }

    @Test
    void runnerOutputIsValidatedAgainstAuthorizedRevisions() {
        OneShotAgentRunner runner = mock(OneShotAgentRunner.class);
        Map<String, Object> bad = reply("L1");
        evidence(bad).put("revisionId", "rev-other");
        when(runner.run(any(), anyInt()))
                .thenReturn(new OneShotAgentRunner.Result("sess-2", mapper.writeValueAsString(bad)));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> plugin(providerWith(chatEndpoint(1L)), runner).execute(runnerInput(Map.of())));
        assertTrue(error.getMessage().contains("超出本次任务授权范围"));
    }

    @Test
    void runnerPromptIncludesAuthorizedMaterialsAndSchema() {
        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        OneShotAgentRunner runner = mock(OneShotAgentRunner.class);
        when(runner.run(prompt.capture(), anyInt()))
                .thenReturn(new OneShotAgentRunner.Result("sess-3",
                        mapper.writeValueAsString(reply("L1"))));
        plugin(providerWith(chatEndpoint(1L)), runner).execute(runnerInput(Map.of()));

        String sent = prompt.getValue();
        assertTrue(sent.contains("只读"));
        assertTrue(sent.contains("JSON Schema"));
        assertTrue(sent.contains("资料修订：rev-1"));
        assertTrue(sent.contains("ALPHA 正文。"));
        assertTrue(sent.contains("- L1 总览"));
    }

    @Test
    void blankResultFailsWithActionableMessage() {
        OpenAiCompatToolChat.Completion completion = new OpenAiCompatToolChat.Completion(
                "  ", List.of(), "stop", 0, 0, 0);
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> executeWithCompletion(input(1L, Map.of()), completion));
        assertTrue(error.getMessage().contains("既未调用 " + AiSummaryPlugin.TOOL_NAME));
    }

    // ---------------- 脚手架 ----------------

    private AnalysisStepResult executeWithCompletion(AnalysisStepInput input,
                                                     OpenAiCompatToolChat.Completion completion) {
        return execute(plugin(providerWith(chatEndpoint(1L))), input, completion);
    }

    private AnalysisStepResult execute(AiSummaryPlugin plugin, AnalysisStepInput input,
                                       OpenAiCompatToolChat.Completion completion) {
        try (MockedStatic<OpenAiCompatToolChat> mocked = mockStatic(OpenAiCompatToolChat.class)) {
            mocked.when(() -> OpenAiCompatToolChat.complete(any(), anyList(), anyList()))
                    .thenReturn(completion);
            return plugin.execute(input);
        }
    }

    private static OpenAiCompatToolChat.Completion completionWith(Map<String, Object> reply) {
        return new OpenAiCompatToolChat.Completion("", List.of(
                new ToolCall("call_1", AiSummaryPlugin.TOOL_NAME, reply)), "tool_calls", 1, 1, 2);
    }

    private AiSummaryPlugin plugin(ModelEndpointProvider spi) {
        return plugin(spi, null);
    }

    private AiSummaryPlugin plugin(ModelEndpointProvider spi, OneShotAgentRunner runner) {
        @SuppressWarnings("unchecked")
        ObjectProvider<ModelEndpointProvider> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(spi);
        @SuppressWarnings("unchecked")
        ObjectProvider<OneShotAgentRunner> runnerProvider = mock(ObjectProvider.class);
        when(runnerProvider.getIfAvailable()).thenReturn(runner);
        // 字典仓库桩返回空清单 → 提示词退回自由文本口径，不影响既有断言
        KnowledgeBusinessDomainRepository domains = mock(KnowledgeBusinessDomainRepository.class);
        KnowledgeContentTypeRepository types = mock(KnowledgeContentTypeRepository.class);
        return new AiSummaryPlugin(provider, runnerProvider, domains, types, mapper);
    }

    @Test
    void classificationCatalogPromptListsActiveDictionaryCodes() {
        KnowledgeBusinessDomainRepository domains = mock(KnowledgeBusinessDomainRepository.class);
        when(domains.findByStatusOrderBySortNoAsc("ACTIVE")).thenReturn(List.of(
                new com.devmind.knowledge.model.KnowledgeBusinessDomainEntity("TECH", "基础技术知识", 2),
                new com.devmind.knowledge.model.KnowledgeBusinessDomainEntity("OPS", "运维故障知识", 4)));
        KnowledgeContentTypeRepository types = mock(KnowledgeContentTypeRepository.class);
        when(types.findByStatusOrderBySortNoAsc("ACTIVE")).thenReturn(List.of(
                new com.devmind.knowledge.model.KnowledgeContentTypeEntity("GUIDE", "操作指南类", 1),
                new com.devmind.knowledge.model.KnowledgeContentTypeEntity("TROUBLE", "故障案例类", 3)));
        AiSummaryPlugin plugin = new AiSummaryPlugin(null, null, domains, types, mapper);

        String prompt = plugin.classificationCatalogPrompt();

        assertTrue(prompt.contains("TECH(基础技术知识)"), prompt);
        assertTrue(prompt.contains("OPS(运维故障知识)"), prompt);
        assertTrue(prompt.contains("GUIDE(操作指南类)"), prompt);
        assertTrue(prompt.contains("TROUBLE(故障案例类)"), prompt);
        assertTrue(prompt.contains("原样输出编码"), prompt);
    }

    @Test
    void classificationCatalogPromptFallsBackWhenCatalogUnavailable() {
        KnowledgeBusinessDomainRepository domains = mock(KnowledgeBusinessDomainRepository.class);
        KnowledgeContentTypeRepository types = mock(KnowledgeContentTypeRepository.class);
        AiSummaryPlugin plugin = new AiSummaryPlugin(null, null, domains, types, mapper);

        String prompt = plugin.classificationCatalogPrompt();

        assertTrue(prompt.contains("字符串数组"), prompt);
        assertFalse(prompt.contains("原样输出编码"), prompt);
    }

    private static ModelEndpointProvider providerWith(ModelEndpointView endpoint) {
        ModelEndpointProvider spi = mock(ModelEndpointProvider.class);
        when(spi.activeEndpoint(endpoint.id())).thenReturn(Optional.of(endpoint));
        when(spi.defaultEndpoint(ModelEndpointView.KIND_CHAT)).thenReturn(Optional.of(endpoint));
        return spi;
    }

    private static ModelEndpointView chatEndpoint(long id) {
        return new ModelEndpointView(id, ModelEndpointView.KIND_CHAT,
                ModelEndpointView.PROVIDER_OPENAI, "e2e 对话端点", "http://127.0.0.1:9", null,
                "fake-chat", null, 5, 0, null, null);
    }

    private static AnalysisStepInput runnerInput(Map<String, String> config) {
        return new AnalysisStepInput("rev-1", "mat-1", "标题", "MD", TEXT, outline(),
                Map.of("source", "manual"), AnalysisContracts.AI_ROUTE_RUNNER, null, config,
                Map.of());
    }

    private static AnalysisStepInput input(Long endpointId, Map<String, String> config) {
        return new AnalysisStepInput("rev-1", "mat-1", "标题", "MD", TEXT, outline(),
                Map.of("source", "manual"), AnalysisContracts.AI_ROUTE_MODEL, endpointId, config,
                Map.of());
    }

    private static final String SECOND_TEXT = "# 第二份\n\nSECOND 正文。\n";

    /** FR-14 多资料输入：rev-1 为主资料，rev-2 为授权协同一份（全文参与）。 */
    private static AnalysisStepInput multiInput(Map<String, String> config) {
        return new AnalysisStepInput("rev-1", "mat-1", "标题", "MD", TEXT, outline(),
                Map.of("source", "manual"), AnalysisContracts.AI_ROUTE_MODEL, 1L, config,
                List.of(new AnalysisStepInput.MaterialInput("rev-1", "mat-1", "标题", "MD",
                                TEXT, outline(), Map.of("source", "manual"), null),
                        new AnalysisStepInput.MaterialInput("rev-2", "mat-2", "第二份", "MD",
                                SECOND_TEXT, secondOutline(), Map.of(), null)),
                Map.of());
    }

    /** 第二份资料解析失败：无正文/目录，只能作为待核实对象。 */
    private static AnalysisStepInput parseFailureInput(Map<String, String> config) {
        return new AnalysisStepInput("rev-1", "mat-1", "标题", "MD", TEXT, outline(),
                Map.of("source", "manual"), AnalysisContracts.AI_ROUTE_MODEL, 1L, config,
                List.of(new AnalysisStepInput.MaterialInput("rev-1", "mat-1", "标题", "MD",
                                TEXT, outline(), Map.of("source", "manual"), null),
                        new AnalysisStepInput.MaterialInput("rev-2", "mat-2", "第二份", "MD",
                                "", List.of(), Map.of(), "解析失败: 文件损坏")),
                Map.of());
    }

    private static List<Map<String, Object>> secondOutline() {
        int a = SECOND_TEXT.indexOf("# 第二份");
        return List.of(section("S1", "第二份", a, SECOND_TEXT.length()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private static List<Map<String, Object>> outline() {
        int a = TEXT.indexOf("# 总览");
        int b = TEXT.indexOf("# 配置");
        int c = TEXT.indexOf("# 附录");
        return List.of(section("L1", "总览", a, b), section("L5", "配置", b, c),
                section("L9", "附录", c, TEXT.length()));
    }

    private static Map<String, Object> section(String ref, String label, int start, int end) {
        return Map.of("ref", ref, "label", label, "kind", "HEADING", "start", start, "end", end);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> reply(String locator) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("summary", "资料摘要");
        reply.put("classification", new LinkedHashMap<>(Map.of(
                "businessDomains", List.of("TECH"), "contentTypes", List.of("GUIDE"))));
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("title", "候选知识");
        candidate.put("conclusion", "按文档执行");
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("revisionId", "rev-1");
        evidence.put("locatorType", "SECTION");
        evidence.put("locator", locator);
        evidence.put("quote", "ALPHA 正文。");
        candidate.put("evidence", List.of(evidence));
        reply.put("candidates", List.of(candidate));
        reply.put("pendingReview", List.of());
        return reply;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> candidate(Map<String, Object> reply) {
        return (Map<String, Object>) ((List<?>) reply.get("candidates")).get(0);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> evidence(Map<String, Object> reply) {
        return (Map<String, Object>) ((List<?>) candidate(reply).get("evidence")).get(0);
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<OpenAiCompatToolChat.Message>> messagesCaptor() {
        return ArgumentCaptor.forClass((Class<List<OpenAiCompatToolChat.Message>>) (Class<?>) List.class);
    }
}
