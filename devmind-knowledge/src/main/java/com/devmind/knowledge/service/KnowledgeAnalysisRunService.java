package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRecommendationView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisResultView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRunView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisStepResultView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisStepRunView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialView;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPlugin;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPluginRegistry;
import com.devmind.knowledge.repo.KnowledgeAnalysisBatchItemRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisStepRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateVersionRepository;
import com.devmind.knowledge.repo.KnowledgeArtifactRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionDomainRepository;
import com.devmind.knowledge.service.KnowledgeAnalysisTemplateService.StepDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CAP-119 FR-11 录入选链与任务固化。
 *
 * <p>选链推荐以知识内容类型优先、业务领域其次排序：双维范围均有声明时必须至少一项交集，
 * 未声明范围的模板作为通用候选。贡献者显式选链或自动收集匹配到唯一最佳模板时，把所选
 * 分类、模板版本、插件配置与授权输入修订清单固化为 {@code knowledge_analysis_run} 与
 * 步骤快照；未选链/类型未知/匹配不明确则记 BASIC（仅基础解析，修订保留待确认标记）。
 * 实际选链同时写到资料修订与本次提交记录，重新选链基于同一修订新建运行并保留历史。</p>
 */
@Service
public class KnowledgeAnalysisRunService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAnalysisRunService.class);

    /** FR-14 多资料分析单次授权上限（控制模型输入规模与授权面）。 */
    private static final int MAX_MULTI_INPUTS = 10;

    private final KnowledgeAnalysisTemplateRepository templates;
    private final KnowledgeAnalysisTemplateVersionRepository versions;
    private final KnowledgeAnalysisRunRepository runs;
    private final KnowledgeAnalysisStepRunRepository stepRuns;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeRevisionDomainRepository revisionDomains;
    private final KnowledgeRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeAnalysisTemplateService templateService;
    private final KnowledgeAnalysisPluginRegistry registry;
    private final KnowledgeAccessGateway gateway;
    private final IdentityService identityService;
    private final KnowledgeAuditService audit;
    private final KnowledgeArtifactService artifacts;
    private final KnowledgeAnalysisExecutionService executionService;
    private final KnowledgeItemRevisionRepository itemRevisions;
    private final KnowledgeAnalysisBatchItemRepository batchItems;
    private final KnowledgeArtifactRepository artifactRepo;
    private final KnowledgeAuthorizationService authorization;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisRunService(KnowledgeAnalysisTemplateRepository templates,
                                       KnowledgeAnalysisTemplateVersionRepository versions,
                                       KnowledgeAnalysisRunRepository runs,
                                       KnowledgeAnalysisStepRunRepository stepRuns,
                                       KnowledgeMaterialRevisionRepository revisions,
                                       KnowledgeRevisionDomainRepository revisionDomains,
                                       KnowledgeRevisionContentTypeRepository revisionContentTypes,
                                       KnowledgeAnalysisTemplateService templateService,
                                       KnowledgeAnalysisPluginRegistry registry,
                                       KnowledgeAccessGateway gateway,
                                       IdentityService identityService,
                                       KnowledgeAuditService audit,
                                       KnowledgeArtifactService artifacts,
                                       KnowledgeAnalysisExecutionService executionService,
                                       KnowledgeItemRevisionRepository itemRevisions,
                                       KnowledgeAnalysisBatchItemRepository batchItems,
                                       KnowledgeArtifactRepository artifactRepo,
                                       KnowledgeAuthorizationService authorization,
                                       ObjectMapper mapper) {
        this.templates = templates;
        this.versions = versions;
        this.runs = runs;
        this.stepRuns = stepRuns;
        this.revisions = revisions;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.templateService = templateService;
        this.registry = registry;
        this.gateway = gateway;
        this.identityService = identityService;
        this.audit = audit;
        this.artifacts = artifacts;
        this.executionService = executionService;
        this.itemRevisions = itemRevisions;
        this.batchItems = batchItems;
        this.artifactRepo = artifactRepo;
        this.authorization = authorization;
        this.mapper = mapper;
    }

    // ---------------- 选链推荐 / 解析 ----------------

    /** 推荐兼容的已发布模板版本；内容类型命中优先，业务领域命中其次。 */
    public List<AnalysisRecommendationView> recommend(List<String> businessDomains,
                                                      List<String> contentTypes) {
        List<String> domains = normalize(businessDomains);
        List<String> types = normalize(contentTypes);
        Map<String, KnowledgeAnalysisTemplateVersionEntity> latestByTemplate = latestPublished();
        List<AnalysisRecommendationView> out = new ArrayList<>();
        for (KnowledgeAnalysisTemplateVersionEntity version : latestByTemplate.values()) {
            List<String> vDomains = readStringList(version.getBusinessDomainsJson());
            List<String> vTypes = readStringList(version.getContentTypesJson());
            List<String> matchedTypes = intersection(types, vTypes);
            List<String> matchedDomains = intersection(domains, vDomains);
            if (!compatible(types, vTypes, domains, vDomains)) {
                continue;
            }
            KnowledgeAnalysisTemplateEntity template = templates.findById(version.getTemplateId()).orElse(null);
            out.add(new AnalysisRecommendationView(version.getTemplateId(), version.getTemplateKey(),
                    template == null ? version.getTemplateKey() : template.getName(),
                    template == null ? null : template.getDescription(), version.getId(),
                    version.getVersion(), vDomains, vTypes, matchedTypes, matchedDomains,
                    matchedTypes.size(), matchedDomains.size(), version.getPublishedAt()));
        }
        out.sort(Comparator.comparingInt(AnalysisRecommendationView::contentTypeMatches).reversed()
                .thenComparing(Comparator.comparingInt(AnalysisRecommendationView::businessDomainMatches).reversed())
                .thenComparing(AnalysisRecommendationView::publishedAt,
                        Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    /**
     * 显式选链（录入或重新选链）：版本必须已发布，且与提交分类兼容。
     * 类型未知或与模板声明范围无交集即拒绝，避免任务固化出无法解释的分类快照。
     */
    public Selection resolve(String templateVersionId, List<String> businessDomains,
                             List<String> contentTypes, String source) {
        String id = trimToNull(templateVersionId);
        if (id == null) {
            throw bad("请选择要执行的分析模板版本");
        }
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板版本不存在: " + id));
        if (!KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
            throw bad("分析模板版本尚未发布，不能执行: " + version.getTemplateKey()
                    + " v" + version.getVersion());
        }
        List<String> domains = normalize(businessDomains);
        List<String> types = normalize(contentTypes);
        List<String> vDomains = readStringList(version.getBusinessDomainsJson());
        List<String> vTypes = readStringList(version.getContentTypesJson());
        if (!types.isEmpty() && !vTypes.isEmpty()
                && intersection(types, vTypes).isEmpty()) {
            throw bad("所选分析模板限定的知识内容类型与提交分类不匹配: " + String.join(",", vTypes));
        }
        if (types.isEmpty() && !vTypes.isEmpty()) {
            throw bad("所选分析模板限定了知识内容类型，请先选择匹配的内容类型: "
                    + String.join(",", vTypes));
        }
        if (!domains.isEmpty() && !vDomains.isEmpty()
                && intersection(domains, vDomains).isEmpty()) {
            throw bad("所选分析模板限定的业务领域与提交分类不匹配: " + String.join(",", vDomains));
        }
        KnowledgeAnalysisTemplateEntity template = templates.findById(version.getTemplateId())
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "分析模板不存在: " + version.getTemplateId()));
        return new Selection(KnowledgeAnalysisRunEntity.MODE_TEMPLATE, template, version,
                templateService.stepsOf(version), source);
    }

    /** FR-19 批量发起前置校验：模板版本必须存在且已发布（未通过则整批 400/404）。 */
    public KnowledgeAnalysisTemplateVersionEntity requirePublishedVersion(String templateVersionId) {
        String id = trimToNull(templateVersionId);
        if (id == null) {
            throw bad("请选择要执行的分析模板版本");
        }
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板版本不存在: " + id));
        if (!KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
            throw bad("分析模板版本尚未发布，不能执行: " + version.getTemplateKey()
                    + " v" + version.getVersion());
        }
        return version;
    }

    /** 按修订实际分类解析选链（批量发起前置兼容性校验用，不创建任务）。 */
    public Selection resolveForRevision(String revisionId, String templateVersionId, String source) {
        KnowledgeMaterialRevisionEntity revision = revisions.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "资料修订不存在: " + revisionId));
        List<String> domains = codesFor(revisionDomains.findByRevisionId(revisionId).stream()
                .map(d -> d.getCode()).toList());
        List<String> types = codesFor(revisionContentTypes.findByRevisionId(revisionId).stream()
                .map(c -> c.getCode()).toList());
        return resolve(templateVersionId, domains, types, source);
    }

    /**
     * FR-19 批量条目创建运行：按批次发起人复原权限与 created_by（异步线程没有请求上下文），
     * 只登记不派发——由批次执行体串行/并发调度步骤执行。
     */
    @Transactional
    public KnowledgeAnalysisRunEntity createRunForBatch(String revisionId, String templateVersionId,
                                                        String actor) {
        KnowledgeMaterialRevisionEntity revision = revisions.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "资料修订不存在: " + revisionId));
        Selection selection = resolveForRevision(revisionId, templateVersionId,
                KnowledgeAnalysisRunEntity.SOURCE_BATCH);
        String owner = trimToNull(actor) == null ? IdentityService.LOCAL_USER : actor;
        KnowledgeAnalysisRunEntity run = persistRun(revision, null, selection, owner,
                List.of(revisionId), false);
        recordSelection(revision, null, selection, run.getId());
        revisions.save(revision);
        audit.record(owner, "material-revision", revisionId, "BATCH_ANALYSIS", true,
                "runId=" + run.getId() + " template=" + selection.template().getTemplateKey()
                        + "@" + selection.version().getVersion());
        return run;
    }

    /**
     * 自动收集选链：仅当内容类型有命中且唯一最佳候选时自动执行，否则回落 BASIC。
     * 类型未知/匹配不明确时修订保留待确认标记，进入待选队列。
     */
    public Selection autoSelect(List<String> businessDomains, List<String> contentTypes) {
        List<AnalysisRecommendationView> candidates = recommend(businessDomains, contentTypes)
                .stream().filter(r -> r.contentTypeMatches() > 0).toList();
        if (candidates.isEmpty()) {
            return Selection.basic(KnowledgeAnalysisRunEntity.SOURCE_AUTO);
        }
        AnalysisRecommendationView best = candidates.get(0);
        boolean unique = candidates.stream().filter(r -> r.contentTypeMatches() == best.contentTypeMatches()
                && r.businessDomainMatches() == best.businessDomainMatches()).count() == 1;
        if (!unique) {
            return Selection.basic(KnowledgeAnalysisRunEntity.SOURCE_AUTO);
        }
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(best.templateVersionId())
                .orElseThrow(() -> new IllegalStateException("推荐结果对应的模板版本丢失: "
                        + best.templateVersionId()));
        KnowledgeAnalysisTemplateEntity template = templates.findById(version.getTemplateId())
                .orElseThrow(() -> new IllegalStateException("推荐结果对应的模板丢失: " + version.getTemplateId()));
        return new Selection(KnowledgeAnalysisRunEntity.MODE_TEMPLATE, template, version,
                templateService.stepsOf(version), KnowledgeAnalysisRunEntity.SOURCE_AUTO);
    }

    /** 按修订已记录的模板版本还原选链快照（重放/同内容新提交复制选链），不做分类兼容性再校验。 */
    public Selection restore(String templateVersionId, String source) {
        String id = trimToNull(templateVersionId);
        if (id == null) {
            return Selection.basic(source);
        }
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板版本不存在: " + id));
        KnowledgeAnalysisTemplateEntity template = templates.findById(version.getTemplateId())
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "分析模板不存在: " + version.getTemplateId()));
        return new Selection(KnowledgeAnalysisRunEntity.MODE_TEMPLATE, template, version,
                templateService.stepsOf(version), source);
    }

    // ---------------- 任务固化 ----------------

    /** 固化任务：运行与步骤快照在同一事务提交，提交后由执行服务异步派发（FR-12）。 */
    @Transactional
    public KnowledgeAnalysisRunEntity createRun(KnowledgeMaterialRevisionEntity revision,
                                                String submissionId, Selection selection, String actor) {
        return persistRun(revision, submissionId, selection, actor, List.of(revision.getId()), true);
    }

    /**
     * FR-14 多资料分析：第一份修订为主资料（任务锚点与分类兼容性按其判定），全部修订按顺序
     * 写入授权输入清单；任一修订对当前用户不可读即 404（不泄露存在性）。
     */
    @Transactional
    public AnalysisRunView createMultiMaterialRun(List<String> revisionIds, String templateVersionId) {
        List<String> ids = normalizeIds(revisionIds);
        if (ids.size() < 2) {
            throw bad("多资料分析至少需要两份资料修订");
        }
        if (ids.size() > MAX_MULTI_INPUTS) {
            throw bad("多资料分析一次最多 " + MAX_MULTI_INPUTS + " 份资料修订");
        }
        List<KnowledgeMaterialRevisionEntity> loaded = new ArrayList<>();
        for (String id : ids) {
            gateway.revision(id);
            loaded.add(revisions.findById(id).orElseThrow(() -> new DevMindException(
                    ErrorCode.NOT_FOUND, "资料修订不存在: " + id)));
        }
        KnowledgeMaterialRevisionEntity primary = loaded.get(0);
        List<String> domains = codesFor(revisionDomains.findByRevisionId(primary.getId()).stream()
                .map(d -> d.getCode()).toList());
        List<String> types = codesFor(revisionContentTypes.findByRevisionId(primary.getId()).stream()
                .map(c -> c.getCode()).toList());
        Selection selection = resolve(templateVersionId, domains, types,
                KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        String actor = identityService.currentActor();
        KnowledgeAnalysisRunEntity run = persistRun(primary, null, selection, actor, ids, true);
        audit.record(actor, "analysis-run", run.getId(), "CREATE_MULTI_ANALYSIS", true,
                "revisions=" + String.join(",", ids) + " template="
                        + selection.template().getTemplateKey() + "@" + selection.version().getVersion());
        return toView(run);
    }

    /**
     * FR-16 模板试跑：任意状态版本（含草稿、已停用）用 1~10 份当前用户可读的样本修订
     * 同步执行一次；产物与步骤快照照常落库，但不进入资料修订的分析历史（SOURCE_TRIAL）。
     * 执行失败不升级为 HTTP 错误，以 FAILED 运行与错误信息随试跑视图返回。
     */
    public AnalysisTrialView trial(String templateVersionId, List<String> revisionIds) {
        String id = trimToNull(templateVersionId);
        if (id == null) {
            throw bad("请选择要试跑的分析模板版本");
        }
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板版本不存在: " + id));
        KnowledgeAnalysisTemplateEntity template = templates.findById(version.getTemplateId())
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "分析模板不存在: " + version.getTemplateId()));
        List<String> ids = normalizeIds(revisionIds);
        if (ids.isEmpty()) {
            throw bad("模板试跑至少需要一份样本资料");
        }
        if (ids.size() > MAX_MULTI_INPUTS) {
            throw bad("模板试跑一次最多 " + MAX_MULTI_INPUTS + " 份样本资料");
        }
        List<KnowledgeMaterialRevisionEntity> loaded = new ArrayList<>();
        for (String revisionId : ids) {
            gateway.revision(revisionId);
            loaded.add(revisions.findById(revisionId).orElseThrow(() -> new DevMindException(
                    ErrorCode.NOT_FOUND, "资料修订不存在: " + revisionId)));
        }
        KnowledgeMaterialRevisionEntity primary = loaded.get(0);
        Selection selection = new Selection(KnowledgeAnalysisRunEntity.MODE_TEMPLATE, template, version,
                templateService.stepsOf(version), KnowledgeAnalysisRunEntity.SOURCE_TRIAL);
        String actor = identityService.currentActor();
        KnowledgeAnalysisRunEntity run = persistRun(primary, null, selection, actor, ids, false);
        try {
            executionService.executeRun(run.getId(), null);
        } catch (RuntimeException e) {
            // 运行与步骤失败状态已落库；试跑以 FAILED 结果返回，便于前端展示失败原因
            log.warn("模板试跑执行失败: runId={} err={}", run.getId(), e.getMessage());
        }
        KnowledgeAnalysisRunEntity finished = runs.findById(run.getId()).orElse(run);
        audit.record(actor, "analysis-run", run.getId(), "TRIAL_ANALYSIS", true,
                "template=" + version.getTemplateKey() + "@" + version.getVersion()
                        + " revisions=" + String.join(",", ids));
        return new AnalysisTrialView(finished.getId(), version.getId(), version.getVersion(),
                version.getStatus(), finished.getStatus(), finished.getError(), ids,
                result(finished.getId()), templateService.diffAgainstCurrent(version.getId()));
    }

    /**
     * FR-14 分析结果聚合：按任务授权的全部修订校验读取权限（未授权 404），再按步骤顺序
     * 汇总成功步骤产物（摘要/分类建议/候选知识/差异/冲突/证据缺口/待核实项）。
     */
    public AnalysisResultView result(String runId) {
        KnowledgeAnalysisRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析任务不存在: " + runId));
        List<String> inputRevisionIds = readStringList(run.getInputRevisionIdsJson());
        if (inputRevisionIds.isEmpty()) {
            inputRevisionIds = List.of(run.getRevisionId());
        }
        for (String revisionId : inputRevisionIds) {
            gateway.revision(revisionId);
        }

        Object summary = null;
        Map<String, Object> classification = Map.of();
        List<Map<String, Object>> candidates = new ArrayList<>();
        List<Map<String, Object>> differences = new ArrayList<>();
        List<Map<String, Object>> conflicts = new ArrayList<>();
        List<String> evidenceGaps = new ArrayList<>();
        List<String> pendingReview = new ArrayList<>();
        List<AnalysisStepResultView> steps = new ArrayList<>();

        for (KnowledgeAnalysisStepRunEntity step : stepRuns.findByRunIdOrderByStepOrderAsc(runId)) {
            Map<String, Object> body = stepBody(step);
            if (body != null) {
                if (summary == null && body.get("summary") != null) {
                    summary = body.get("summary");
                }
                if (classification.isEmpty() && body.get("classification") instanceof Map<?, ?> map) {
                    classification = stringMap(map);
                }
                candidates.addAll(objectMaps(body.get("candidates")));
                differences.addAll(objectMaps(body.get("differences")));
                conflicts.addAll(objectMaps(body.get("conflicts")));
                addStrings(evidenceGaps, body.get("evidenceGaps"));
                addStrings(pendingReview, body.get("pendingReview"));
            }
            steps.add(new AnalysisStepResultView(step.getId(), step.getStepKey(), step.getName(),
                    step.getStepOrder(), step.getPluginId(), step.getPluginVersion(),
                    step.getStatus(), step.getAiRoute(), step.getAiSessionId(),
                    step.getInvalidatedReason(), step.getReuseSourceStepRunId(), body));
        }
        return new AnalysisResultView(run.getId(), run.getRevisionId(), run.getMaterialId(),
                inputRevisionIds, run.getStatus(), run.getTemplateKey(), run.getTemplateVersion(),
                summary, classification, candidates, differences, conflicts,
                List.copyOf(new LinkedHashSet<>(evidenceGaps)),
                List.copyOf(new LinkedHashSet<>(pendingReview)), run.getError(), steps);
    }

    private KnowledgeAnalysisRunEntity persistRun(KnowledgeMaterialRevisionEntity revision,
                                                  String submissionId, Selection selection,
                                                  String actor, List<String> inputRevisionIds,
                                                  boolean dispatch) {
        if (selection == null || !selection.isTemplate()) {
            throw bad("仅模板选链会创建分析任务");
        }
        List<String> domains = codesFor(
                revisionDomains.findByRevisionId(revision.getId()).stream()
                        .map(d -> d.getCode()).toList());
        List<String> types = codesFor(
                revisionContentTypes.findByRevisionId(revision.getId()).stream()
                        .map(c -> c.getCode()).toList());
        Instant now = Instant.now();
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId(KnowledgeIds.of("aran"));
        run.setMaterialId(revision.getMaterialId());
        run.setRevisionId(revision.getId());
        run.setSubmissionId(submissionId);
        run.setMode(selection.mode());
        run.setTemplateId(selection.template().getId());
        run.setTemplateKey(selection.template().getTemplateKey());
        run.setTemplateVersion(selection.version().getVersion());
        run.setTemplateVersionId(selection.version().getId());
        run.setBusinessDomainsJson(writeJson(domains));
        run.setContentTypesJson(writeJson(types));
        run.setInputRevisionIdsJson(writeJson(inputRevisionIds));
        run.setSelectionSource(selection.source());
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        run.setCreatedBy(actor);
        run.setCreatedAt(now);
        runs.save(run);
        for (StepDefinition step : selection.steps()) {
            KnowledgeAnalysisStepRunEntity stepRun = new KnowledgeAnalysisStepRunEntity();
            stepRun.setId(KnowledgeIds.of("asr"));
            stepRun.setRunId(run.getId());
            stepRun.setStepKey(step.stepKey());
            stepRun.setName(step.name());
            stepRun.setStepOrder(step.order());
            stepRun.setPluginId(step.pluginId());
            stepRun.setPluginVersion(step.pluginVersion());
            stepRun.setPluginType(pluginType(step.pluginId(), step.pluginVersion()));
            stepRun.setConfigJson(writeJson(step.config() == null ? Map.of() : step.config()));
            stepRun.setRequired(step.required());
            stepRun.setTimeoutSeconds(step.timeoutSeconds());
            stepRun.setMaxAttempts(step.maxAttempts());
            stepRun.setAiRoute(step.aiRoute());
            stepRun.setModelEndpointId(step.modelEndpointId());
            stepRun.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
            stepRuns.save(stepRun);
        }
        if (dispatch) {
            executionService.scheduleAfterCommit(run.getId());
        }
        return run;
    }

    /** 把实际选链写到资料修订与本次提交记录；BASIC 显式记录且清空模板/运行指针。 */
    public void recordSelection(KnowledgeMaterialRevisionEntity revision,
                                KnowledgeSubmissionEntity submission, Selection selection,
                                String runId) {
        String mode = selection == null ? KnowledgeAnalysisRunEntity.MODE_BASIC : selection.mode();
        boolean isTemplate = selection != null && selection.isTemplate();
        String templateId = !isTemplate ? null : selection.template().getId();
        String templateKey = !isTemplate ? null : selection.template().getTemplateKey();
        Integer templateVersion = !isTemplate ? null : selection.version().getVersion();
        String templateVersionId = !isTemplate ? null : selection.version().getId();
        revision.setAnalysisMode(mode);
        revision.setAnalysisTemplateId(templateId);
        revision.setAnalysisTemplateKey(templateKey);
        revision.setAnalysisTemplateVersion(templateVersion);
        revision.setAnalysisTemplateVersionId(templateVersionId);
        revision.setAnalysisRunId(runId);
        if (submission != null) {
            submission.setAnalysisMode(mode);
            submission.setAnalysisTemplateId(templateId);
            submission.setAnalysisTemplateKey(templateKey);
            submission.setAnalysisTemplateVersion(templateVersion);
            submission.setAnalysisTemplateVersionId(templateVersionId);
            submission.setAnalysisRunId(runId);
        }
    }

    // ---------------- 查询 / 重新选链 ----------------

    public List<AnalysisRunView> runs(String revisionId) {
        gateway.revision(revisionId);
        return runs.findByRevisionIdOrderByCreatedAtDesc(revisionId).stream()
                // FR-16 试跑不进入资料修订的分析历史（可直接按 runId 查看结果）
                .filter(run -> !KnowledgeAnalysisRunEntity.SOURCE_TRIAL.equals(run.getSelectionSource()))
                .map(this::toView).toList();
    }

    public AnalysisRunView run(String runId) {
        KnowledgeAnalysisRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析任务不存在: " + runId));
        gateway.revision(run.getRevisionId());
        return toView(run);
    }

    /** 重新选链：基于同一修订发起新任务，原任务与历史结果保留。 */
    @Transactional
    public AnalysisRunView reselect(String revisionId, String templateVersionId) {
        gateway.revision(revisionId);
        KnowledgeMaterialRevisionEntity revision = revisions.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "资料修订不存在: " + revisionId));
        List<String> domains = codesFor(revisionDomains.findByRevisionId(revisionId).stream()
                .map(d -> d.getCode()).toList());
        List<String> types = codesFor(revisionContentTypes.findByRevisionId(revisionId).stream()
                .map(c -> c.getCode()).toList());
        Selection selection = resolve(templateVersionId, domains, types,
                KnowledgeAnalysisRunEntity.SOURCE_RESELECT);
        String actor = identityService.currentActor();
        KnowledgeAnalysisRunEntity run = createRun(revision, null, selection, actor);
        recordSelection(revision, null, selection, run.getId());
        revisions.save(revision);
        audit.record(actor, "material-revision", revisionId, "RESELECT_ANALYSIS", true,
                "runId=" + run.getId() + " template=" + selection.template().getTemplateKey()
                        + "@" + selection.version().getVersion());
        return toView(run);
    }

    /**
     * FR-12 失败重试：复位未成功步骤（保留尝试次数）后重新派发；已成功步骤按输入指纹复用，
     * 不重跑。排队/执行中或已成功的运行不可重试，防止并发重复执行。
     */
    @Transactional
    public AnalysisRunView retry(String runId) {
        KnowledgeAnalysisRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析任务不存在: " + runId));
        gateway.revision(run.getRevisionId());
        if (KnowledgeAnalysisRunEntity.STATUS_QUEUED.equals(run.getStatus())
                || KnowledgeAnalysisRunEntity.STATUS_RUNNING.equals(run.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "分析任务正在排队或执行，不能重试: " + runId);
        }
        if (KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED.equals(run.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "分析任务已成功，无需重试: " + runId);
        }
        for (KnowledgeAnalysisStepRunEntity step : stepRuns.findByRunIdOrderByStepOrderAsc(runId)) {
            if (KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED.equals(step.getStatus())) {
                continue;
            }
            step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
            step.setError(null);
            step.setStartedAt(null);
            step.setFinishedAt(null);
            stepRuns.save(step);
        }
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        run.setError(null);
        run.setStartedAt(null);
        run.setFinishedAt(null);
        runs.save(run);
        String actor = identityService.currentActor();
        audit.record(actor, "analysis-run", runId, "RETRY_ANALYSIS", true,
                "revision=" + run.getRevisionId() + " template=" + run.getTemplateKey());
        executionService.scheduleAfterCommit(runId);
        return toView(run);
    }

    // ---------------- 删除（FR-23） ----------------

    /**
     * FR-23 删除分析运行：终态（SUCCEEDED/FAILED/SKIPPED）运行可由创建人本人或持有
     * manage-analysis 授权的管理员删除；QUEUED/RUNNING 409。被回流草稿上游
     * （保住 FR-15 追溯链）、批次台账或资料修订当前选链指针引用的运行 409 并说明引用方；
     * 其他步骤指向被删步骤的指纹复用引用置空降级。级联删除步骤执行行与 ANALYSIS_STEP
     * 产物；整体事务包裹，部分失败回滚。无权删除按 404 处理（不泄露存在性）。
     */
    @Transactional
    public void deleteRun(String runId) {
        KnowledgeAnalysisRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析任务不存在: " + runId));
        String actor = identityService.currentActor();
        boolean allowed = actor.equals(run.getCreatedBy()) || authorization.canManageAnalysis();
        if (!allowed) {
            audit.record(actor, "analysis-run", runId, "DELETE", false, "ACL_DENY");
            throw new DevMindException(ErrorCode.NOT_FOUND, "分析任务不存在或无权删除");
        }
        if (KnowledgeAnalysisRunEntity.STATUS_QUEUED.equals(run.getStatus())
                || KnowledgeAnalysisRunEntity.STATUS_RUNNING.equals(run.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "分析任务正在排队或执行，不能删除: " + runId);
        }
        if (itemRevisions.existsByUpstreamAnalysisRunId(runId)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "分析任务已被回流知识草稿引用（上游追溯链），不能删除: " + runId);
        }
        if (batchItems.existsByRunId(runId)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "分析任务被批量分析批次台账引用，不能删除: " + runId);
        }
        if (revisions.existsByAnalysisRunId(runId)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "分析任务是资料修订当前选链，请先重新选链再删除: " + runId);
        }
        List<String> stepIds = stepRuns.findByRunIdOrderByStepOrderAsc(runId).stream()
                .map(KnowledgeAnalysisStepRunEntity::getId).toList();
        if (!stepIds.isEmpty()) {
            // 其他运行的复用来源指向被删步骤：置空降级为「来源已删除」，不阻塞删除
            List<KnowledgeAnalysisStepRunEntity> references =
                    stepRuns.findByReuseSourceStepRunIdIn(stepIds).stream()
                            .filter(s -> !runId.equals(s.getRunId())).toList();
            for (KnowledgeAnalysisStepRunEntity reference : references) {
                reference.setReuseSourceStepRunId(null);
            }
            stepRuns.saveAll(references);
            artifactRepo.deleteByStepRunIdIn(stepIds);
        }
        stepRuns.deleteByRunId(runId);
        runs.delete(run);
        audit.record(actor, "analysis-run", runId, "DELETE", true,
                "revision=" + run.getRevisionId() + " template=" + run.getTemplateKey()
                        + " steps=" + stepIds.size());
        log.info("分析运行已删除: runId={} steps={} actor={}", runId, stepIds.size(), actor);
    }

    // ---------------- 视图 / 工具 ----------------

    private Map<String, Object> stepBody(KnowledgeAnalysisStepRunEntity step) {
        if (step.getArtifactId() == null) {
            return null;
        }
        KnowledgeArtifactEntity artifact = artifacts.stepArtifact(step.getId()).orElse(null);
        if (artifact == null || artifact.getBody() == null || artifact.getBody().isBlank()) {
            return null;
        }
        try {
            Object value = mapper.readValue(artifact.getBody(), Object.class);
            return value instanceof Map<?, ?> map ? stringMap(map) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> stringMap(Map<?, ?> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private static List<Map<String, Object>> objectMaps(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add(stringMap(map));
            }
        }
        return out;
    }

    private static void addStrings(List<String> target, Object value) {
        if (!(value instanceof List<?> list)) {
            return;
        }
        for (Object item : list) {
            if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty()) {
                    target.add(text);
                }
            }
        }
    }

    private static List<String> normalizeIds(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            String id = trimToNull(value);
            if (id != null) {
                unique.add(id);
            }
        }
        return List.copyOf(unique);
    }

    private AnalysisRunView toView(KnowledgeAnalysisRunEntity run) {
        List<AnalysisStepRunView> steps = stepRuns.findByRunIdOrderByStepOrderAsc(run.getId()).stream()
                .map(s -> new AnalysisStepRunView(s.getId(), s.getStepKey(), s.getName(),
                        s.getStepOrder(), s.getPluginId(), s.getPluginVersion(), s.getPluginType(),
                        readMap(s.getConfigJson()), s.isRequired(), s.getTimeoutSeconds(),
                        s.getMaxAttempts(), s.getAiRoute(), s.getModelEndpointId(),
                        s.getAiEndpointId(), s.getAiModel(), s.getAiParamsJson(),
                        s.getAiSessionId(), s.getStatus(),
                        s.getAttempts(), s.getInputFingerprint(), s.getArtifactId(),
                        s.getInvalidatedReason(), s.getReuseSourceStepRunId(), s.getError(),
                        s.getStartedAt(), s.getFinishedAt()))
                .toList();
        return new AnalysisRunView(run.getId(), run.getMaterialId(), run.getRevisionId(),
                run.getSubmissionId(), run.getMode(), run.getTemplateId(), run.getTemplateKey(),
                run.getTemplateVersion(), run.getTemplateVersionId(),
                readStringList(run.getBusinessDomainsJson()), readStringList(run.getContentTypesJson()),
                readStringList(run.getInputRevisionIdsJson()), run.getSelectionSource(),
                run.getStatus(), run.getCreatedBy(), run.getCreatedAt(), run.getStartedAt(),
                run.getFinishedAt(), run.getError(), steps);
    }

    /** 每个模板取版本号最高的已发布版本（模板发布新版本后推荐自动跟随）。 */
    private Map<String, KnowledgeAnalysisTemplateVersionEntity> latestPublished() {
        Map<String, KnowledgeAnalysisTemplateVersionEntity> latest = new HashMap<>();
        for (KnowledgeAnalysisTemplateVersionEntity version : versions.findByStatus(
                KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED)) {
            latest.merge(version.getTemplateId(), version,
                    (a, b) -> a.getVersion() >= b.getVersion() ? a : b);
        }
        return latest;
    }

    /**
     * 兼容性：内容类型未定时只允许未声明类型的通用模板；双方均声明领域时必须交集，
     * 未声明领域不构成约束（业务领域只用于缩小候选）。
     */
    private static boolean compatible(List<String> types, List<String> vTypes,
                                      List<String> domains, List<String> vDomains) {
        if (!types.isEmpty()) {
            if (!vTypes.isEmpty() && intersection(types, vTypes).isEmpty()) {
                return false;
            }
        } else if (!vTypes.isEmpty()) {
            return false;
        }
        return domains.isEmpty() || vDomains.isEmpty() || !intersection(domains, vDomains).isEmpty();
    }

    private static List<String> intersection(List<String> left, List<String> right) {
        if (left.isEmpty() || right.isEmpty()) {
            return List.of();
        }
        Set<String> r = new LinkedHashSet<>(right);
        return left.stream().filter(r::contains).distinct().toList();
    }

    private static List<String> normalize(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String value : values) {
            String code = trimToNull(value);
            if (code != null) {
                unique.add(code.toUpperCase(java.util.Locale.ROOT));
            }
        }
        return List.copyOf(unique);
    }

    private static List<String> codesFor(List<String> codes) {
        return normalize(codes);
    }

    private String pluginType(String pluginId, String pluginVersion) {
        return registry.find(pluginId, pluginVersion)
                .map(KnowledgeAnalysisPlugin::type).orElse("MISSING");
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "分析任务序列化失败: " + e.getMessage(), e);
        }
    }

    private Map<String, String> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private List<String> readStringList(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static DevMindException bad(String message) {
        return new DevMindException(ErrorCode.BAD_REQUEST, message);
    }

    /**
     * 选链结果：TEMPLATE 携带模板与版本实体及步骤快照；BASIC 仅记录模式。
     * {@code source} ∈ MANUAL/AUTO/RESELECT，落到运行记录便于追溯。
     */
    public record Selection(String mode, KnowledgeAnalysisTemplateEntity template,
                            KnowledgeAnalysisTemplateVersionEntity version,
                            List<StepDefinition> steps, String source) {

        public static Selection basic(String source) {
            return new Selection(KnowledgeAnalysisRunEntity.MODE_BASIC, null, null, List.of(), source);
        }

        public boolean isTemplate() {
            return KnowledgeAnalysisRunEntity.MODE_TEMPLATE.equals(mode);
        }
    }
}
