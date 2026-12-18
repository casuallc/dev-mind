package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisResultView;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ApplicabilityInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.EvidenceInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CAP-119 FR-15 分析成果回流审核。
 *
 * <p>用户从成功分析任务的候选知识中选定条目，回流为新的知识草稿：草稿保留上游
 * {@code analysis_run}、证据（资料修订 + 章节/页码/单元格 + 引文）与任务授权输入修订清单；
 * AI 分类只写 {@code SUGGESTED}，人工确认值另存，草稿沿 FR-05 提交/审核/发布链路推进。
 * 回流只新增条目与草稿，不覆盖任何历史结果或已发布修订；重跑分析后再次回流会生成新的草稿。
 * 读取结果与落库前都会按任务授权输入清单重新校验资料读取权限。</p>
 */
@Service
public class KnowledgeAnalysisFlowBackService {

    private final KnowledgeAnalysisRunService runService;
    private final KnowledgeItemService itemService;
    private final IdentityService identityService;
    private final KnowledgeAuditService audit;

    public KnowledgeAnalysisFlowBackService(KnowledgeAnalysisRunService runService,
                                            KnowledgeItemService itemService,
                                            IdentityService identityService,
                                            KnowledgeAuditService audit) {
        this.runService = runService;
        this.itemService = itemService;
        this.identityService = identityService;
        this.audit = audit;
    }

    /**
     * @param candidateIndexes 候选知识下标（空=全部）；越界或重复下标按 400 拒绝
     * @return 新建草稿修订视图（每个候选一份）
     */
    @Transactional
    public List<ItemRevisionView> flowBack(String runId, List<Integer> candidateIndexes) {
        AnalysisResultView result = runService.result(runId);
        if (!KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED.equals(result.status())) {
            throw new DevMindException(ErrorCode.CONFLICT, "分析任务未成功，不能回流成果");
        }
        List<Map<String, Object>> candidates = result.candidates();
        if (candidates.isEmpty()) {
            throw new DevMindException(ErrorCode.CONFLICT, "分析结果没有候选知识，无可回流草稿");
        }
        List<Integer> indexes = selectIndexes(candidateIndexes, candidates.size());
        List<String> inputRevisionIds = result.inputRevisionIds();
        List<String> suggestedDomains = strings(result.classification().get("businessDomains"));
        List<String> suggestedTypes = strings(result.classification().get("contentTypes"));

        List<ItemRevisionView> drafts = new ArrayList<>();
        for (int index : indexes) {
            ItemDraftRequest request = toDraft(candidates.get(index), index, result, inputRevisionIds,
                    suggestedDomains, suggestedTypes);
            drafts.add(itemService.create(request).revisions().get(0));
        }
        String actor = identityService.currentActor();
        audit.record(actor, "analysis-run", runId, "FLOW_BACK_DRAFTS", true,
                "candidates=" + indexes + " drafts=" + drafts.size());
        return drafts;
    }

    private ItemDraftRequest toDraft(Map<String, Object> candidate, int index, AnalysisResultView result,
                                     List<String> inputRevisionIds, List<String> suggestedDomains,
                                     List<String> suggestedTypes) {
        String title = text(candidate.get("title"));
        String conclusion = text(candidate.get("conclusion"));
        if (title == null) {
            throw bad(index, "缺少标题");
        }
        if (conclusion == null) {
            throw bad(index, "缺少结论");
        }
        Boolean needsVerification = Boolean.TRUE.equals(candidate.get("needsVerification"))
                ? Boolean.TRUE : null;
        List<String> dropped = new ArrayList<>();
        List<ApplicabilityInput> applicability = applicability(candidate.get("applicability"), dropped);
        if (!dropped.isEmpty()) {
            // 存量结果可能由旧版插件解析（未知维度未过滤），回流兜底丢弃并强制人工确认
            needsVerification = Boolean.TRUE;
        }
        return new ItemDraftRequest(title, conclusion, null,
                List.of(), null, List.of(), null,
                evidence(candidate.get("evidence"), index, inputRevisionIds),
                applicability,
                result.runId(), suggestedDomains, suggestedTypes, inputRevisionIds, needsVerification);
    }

    /** 证据只允许指向本次任务授权的输入修订；越界说明产物被篡改或已失去授权，按 400 拒绝。 */
    private List<EvidenceInput> evidence(Object raw, int index, List<String> inputRevisionIds) {
        List<EvidenceInput> out = new ArrayList<>();
        for (Map<String, Object> row : maps(raw)) {
            String revisionId = text(row.get("revisionId"));
            if (revisionId == null) {
                throw bad(index, "证据缺少资料修订");
            }
            if (!inputRevisionIds.contains(revisionId)) {
                throw bad(index, "证据指向任务授权范围外的资料修订: " + revisionId);
            }
            out.add(new EvidenceInput(revisionId, text(row.get("locatorType")),
                    text(row.get("locator")), text(row.get("quote"))));
        }
        return out;
    }

    private List<ApplicabilityInput> applicability(Object raw, List<String> dropped) {
        List<ApplicabilityInput> out = new ArrayList<>();
        for (Map<String, Object> row : maps(raw)) {
            String dimension = text(row.get("dimension"));
            String operator = text(row.get("operator"));
            String value = text(row.get("value"));
            String start = text(row.get("startValue"));
            String end = text(row.get("endValue"));
            // AI 产物的残缺/未知形状不 400 整批：丢弃该行并强制人工确认（与未知维度同口径，
            // 维度无明细=未声明不命中，fail-closed 不放大适用范围）
            boolean malformed = dimension == null
                    || !KnowledgeItemApplicabilityEntity.KNOWN_DIMENSIONS.contains(dimension)
                    || !OPERATORS.contains(operator)
                    || (KnowledgeItemApplicabilityEntity.OP_RANGE.equals(operator)
                            && (start == null || end == null))
                    || ((KnowledgeItemApplicabilityEntity.OP_EQ.equals(operator)
                            || KnowledgeItemApplicabilityEntity.OP_IN.equals(operator))
                            && value == null);
            if (malformed) {
                dropped.add(dimension + "(" + operator + " " + value + ")");
                continue;
            }
            out.add(new ApplicabilityInput(dimension, operator, value, start, end,
                    text(row.get("unit")), Boolean.FALSE));
        }
        return out;
    }

    private static final Set<String> OPERATORS = Set.of(
            KnowledgeItemApplicabilityEntity.OP_EQ, KnowledgeItemApplicabilityEntity.OP_IN,
            KnowledgeItemApplicabilityEntity.OP_RANGE, KnowledgeItemApplicabilityEntity.OP_ALL,
            KnowledgeItemApplicabilityEntity.OP_UNKNOWN);

    private static List<Integer> selectIndexes(List<Integer> requested, int size) {
        if (requested == null || requested.isEmpty()) {
            List<Integer> all = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                all.add(i);
            }
            return all;
        }
        LinkedHashSet<Integer> unique = new LinkedHashSet<>();
        for (Integer index : requested) {
            if (index == null || index < 0 || index >= size) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "候选下标越界: " + index + "（有效范围 0~" + (size - 1) + "）");
            }
            unique.add(index);
        }
        return List.copyOf(unique);
    }

    private static List<Map<String, Object>> maps(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (item instanceof Map<?, ?> rawMap) {
                LinkedHashMap<String, Object> map = new LinkedHashMap<>();
                rawMap.forEach((key, value) -> map.put(String.valueOf(key), value));
                out.add(map);
            }
        }
        return out;
    }

    private static List<String> strings(Object raw) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            String value = text(item);
            if (value != null) {
                out.add(value);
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

    private static DevMindException bad(int index, String message) {
        return new DevMindException(ErrorCode.BAD_REQUEST, "候选 #" + (index + 1) + " " + message);
    }
}
