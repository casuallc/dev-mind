package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisResultView;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-15：分析成果回流——候选下标选择、上游任务/证据/授权输入清单保留、
 * AI 分类只作建议、非成功任务与越界/越权证据拒绝、重跑只新增草稿。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAnalysisFlowBackServiceTest {

    @Mock KnowledgeAnalysisRunService runService;
    @Mock KnowledgeItemService itemService;
    @Mock IdentityService identityService;
    @Mock KnowledgeAuditService audit;

    private KnowledgeAnalysisFlowBackService service;

    @BeforeEach
    void setUp() {
        service = new KnowledgeAnalysisFlowBackService(runService, itemService, identityService, audit);
        when(identityService.currentActor()).thenReturn("alice");
        when(itemService.create(any())).thenAnswer(inv -> {
            ItemDraftRequest request = inv.getArgument(0);
            return new ItemDetailView(itemView(request.title()), List.of(revisionView(request.title())));
        });
    }

    @Test
    void flowBackAllCandidatesPreservesRunEvidenceInputsAndSuggestions() {
        Map<String, Object> classification = new LinkedHashMap<>();
        classification.put("businessDomains", List.of("TECH"));
        classification.put("contentTypes", List.of("GUIDE"));
        Map<String, Object> first = new LinkedHashMap<>();
        first.put("title", "候选一");
        first.put("conclusion", "结论一");
        first.put("needsVerification", true);
        first.put("evidence", List.of(evidence("rev_1", "SECTION", "L1", "原文一")));
        first.put("applicability", List.of(applicability("VERSION", "EQ", "8.0")));
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("title", "候选二");
        second.put("conclusion", "结论二");
        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", classification,
                List.of(first, second)));

        List<ItemRevisionView> drafts = service.flowBack("aran_1", null);

        assertThat(drafts).hasSize(2);
        ArgumentCaptor<ItemDraftRequest> captor = ArgumentCaptor.forClass(ItemDraftRequest.class);
        verify(itemService, times(2)).create(captor.capture());
        ItemDraftRequest request = captor.getAllValues().get(0);
        assertThat(request.title()).isEqualTo("候选一");
        assertThat(request.conclusion()).isEqualTo("结论一");
        assertThat(request.upstreamAnalysisRunId()).isEqualTo("aran_1");
        assertThat(request.upstreamInputRevisionIds()).containsExactly("rev_1", "rev_2");
        assertThat(request.suggestedBusinessDomains()).containsExactly("TECH");
        assertThat(request.suggestedContentTypes()).containsExactly("GUIDE");
        assertThat(request.needsVerification()).isTrue();
        // AI 分类只作建议，不冒充人工确认值
        assertThat(request.businessDomains()).isEmpty();
        assertThat(request.contentTypes()).isEmpty();
        assertThat(request.evidence()).hasSize(1);
        assertThat(request.evidence().get(0).materialRevisionId()).isEqualTo("rev_1");
        assertThat(request.evidence().get(0).locatorType()).isEqualTo("SECTION");
        assertThat(request.evidence().get(0).locator()).isEqualTo("L1");
        assertThat(request.evidence().get(0).quote()).isEqualTo("原文一");
        assertThat(request.applicability()).hasSize(1);
        assertThat(request.applicability().get(0).confirmed()).isFalse();

        ItemDraftRequest secondRequest = captor.getAllValues().get(1);
        assertThat(secondRequest.title()).isEqualTo("候选二");
        assertThat(secondRequest.needsVerification()).isNull();
        assertThat(secondRequest.evidence()).isEmpty();
        verify(audit).record(eq("alice"), eq("analysis-run"), eq("aran_1"), eq("FLOW_BACK_DRAFTS"),
                eq(true), anyString());
    }

    @Test
    void flowBackSelectsOnlyRequestedCandidatesAndRejectsOutOfRange() {
        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", Map.of(),
                List.of(candidate("候选一"), candidate("候选二"))));

        List<ItemRevisionView> drafts = service.flowBack("aran_1", List.of(1));
        assertThat(drafts).hasSize(1);
        ArgumentCaptor<ItemDraftRequest> captor = ArgumentCaptor.forClass(ItemDraftRequest.class);
        verify(itemService).create(captor.capture());
        assertThat(captor.getValue().title()).isEqualTo("候选二");

        assertThatThrownBy(() -> service.flowBack("aran_1", List.of(2)))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    void flowBackRejectsUnfinishedRunAndEmptyCandidates() {
        when(runService.result("aran_1")).thenReturn(result("FAILED", Map.of(), List.of()));
        assertThatThrownBy(() -> service.flowBack("aran_1", null))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);

        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", Map.of(), List.of()));
        assertThatThrownBy(() -> service.flowBack("aran_1", null))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    void flowBackRejectsEvidenceOutsideAuthorizedInputs() {
        Map<String, Object> candidate = candidate("候选一");
        candidate.put("evidence", List.of(evidence("rev_9", "SECTION", "L1", "越权引文")));
        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", Map.of(), List.of(candidate)));

        assertThatThrownBy(() -> service.flowBack("aran_1", null))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("任务授权范围外")
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);
    }

    @Test
    void flowBackDropsUnknownApplicabilityDimensionFromLegacyResults() {
        // 存量分析结果由旧版插件解析，未知维度未过滤已落库；回流时兜底丢弃并强制人工确认
        Map<String, Object> candidate = candidate("候选一");
        candidate.put("applicability", List.of(
                applicability("VERSION", "EQ", "3.2"),
                applicability("INSTALLTYPE", "EQ", "fresh")));
        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", Map.of(), List.of(candidate)));

        List<ItemRevisionView> drafts = service.flowBack("aran_1", null);

        assertThat(drafts).hasSize(1);
        ArgumentCaptor<ItemDraftRequest> captor = ArgumentCaptor.forClass(ItemDraftRequest.class);
        verify(itemService).create(captor.capture());
        ItemDraftRequest request = captor.getValue();
        assertThat(request.applicability()).hasSize(1);
        assertThat(request.applicability().get(0).dimension()).isEqualTo("VERSION");
        assertThat(request.needsVerification()).isTrue();
    }

    @Test
    void flowBackDropsMalformedApplicabilityInsteadOfFailingWholeBatch() {
        // AI 产物常见残缺：RANGE 缺起止值、EQ 缺取值、未知操作符——不能 400 整批，
        // 丢弃残缺行并强制人工确认（维度无明细=未声明不命中，fail-closed）
        Map<String, Object> candidate = candidate("候选一");
        Map<String, Object> rangeNoBounds = new LinkedHashMap<>();
        rangeNoBounds.put("dimension", "DEPENDENCY");
        rangeNoBounds.put("operator", "RANGE");
        Map<String, Object> eqNoValue = new LinkedHashMap<>();
        eqNoValue.put("dimension", "ENV");
        eqNoValue.put("operator", "EQ");
        Map<String, Object> badOperator = new LinkedHashMap<>();
        badOperator.put("dimension", "VERSION");
        badOperator.put("operator", "BETWEEN");
        badOperator.put("value", "3.x");
        candidate.put("applicability", List.of(
                applicability("VERSION", "EQ", "3.13"),
                rangeNoBounds, eqNoValue, badOperator));
        when(runService.result("aran_1")).thenReturn(result("SUCCEEDED", Map.of(), List.of(candidate)));

        List<ItemRevisionView> drafts = service.flowBack("aran_1", null);

        assertThat(drafts).hasSize(1);
        ArgumentCaptor<ItemDraftRequest> captor = ArgumentCaptor.forClass(ItemDraftRequest.class);
        verify(itemService).create(captor.capture());
        ItemDraftRequest request = captor.getValue();
        assertThat(request.applicability()).hasSize(1);
        assertThat(request.applicability().get(0).dimension()).isEqualTo("VERSION");
        assertThat(request.needsVerification()).isTrue();
    }

    // ---------------- 帮助 ----------------

    private static Map<String, Object> candidate(String title) {
        Map<String, Object> candidate = new LinkedHashMap<>();
        candidate.put("title", title);
        candidate.put("conclusion", title + "结论");
        return candidate;
    }

    private static Map<String, Object> evidence(String revisionId, String type, String locator,
                                                String quote) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("revisionId", revisionId);
        row.put("locatorType", type);
        row.put("locator", locator);
        row.put("quote", quote);
        return row;
    }

    private static Map<String, Object> applicability(String dimension, String operator, String value) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("dimension", dimension);
        row.put("operator", operator);
        row.put("value", value);
        return row;
    }

    private static AnalysisResultView result(String status, Map<String, Object> classification,
                                             List<Map<String, Object>> candidates) {
        return new AnalysisResultView("aran_1", "rev_1", "mat_1", List.of("rev_1", "rev_2"),
                status, "guide", 1, "摘要", classification, candidates, List.of(), List.of(),
                List.of(), List.of(), null, List.of());
    }

    private static ItemView itemView(String title) {
        return new ItemView("item_1", title, "DRAFT", "INTERNAL", 1, null, null, null,
                false, false, "alice", null, null);
    }

    private static ItemRevisionView revisionView(String title) {
        return new ItemRevisionView("irev_1", "item_1", 1, title, title + "结论", null,
                "DRAFT", "INTERNAL", true, null, false, true, List.of(), List.of(),
                List.of(), List.of(), null, null, "alice", null, null, null, null, null,
                null, "aran_1", List.of("rev_1", "rev_2"), null, null);
    }
}
