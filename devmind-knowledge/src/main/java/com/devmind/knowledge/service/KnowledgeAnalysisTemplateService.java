package com.devmind.knowledge.service;

import com.devmind.common.agent.AgentNodeConnector;
import com.devmind.common.agent.OneShotAgentRunner;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.AnalysisStepRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.PublishRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.RollbackRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateCreateRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateVersionRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisPluginView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisStepView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateVersionView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialDiffView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialStepDiffView;
import com.devmind.knowledge.dto.KnowledgeViews.ConfigFieldView;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.plugin.AnalysisContracts;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPlugin;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPluginRegistry;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateVersionRepository;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CAP-119 FR-10 分析模板：以已注册插件配置有序步骤，线性版本化与发布。
 *
 * <p>M2 提供创建、追加版本、发布；FR-16 补齐停用/回退/删除与试跑差异。版本内容一经创建
 * 不可变：回退以历史版本内容生成新的已发布版本，停用只改状态不改内容，被启用（已发布）
 * 或运行中任务引用的版本禁止删除。发布校验步骤依赖（插件注册、前序插件、输入类型）与 AI
 * 执行端能力（MODEL 路由要求默认/指定对话端点可用；FR-17 起 RUNNER 路由要求 Runner 能力已
 * 装配且平台默认 Agent 节点在线）；结构化问题在创建草稿时即校验，执行端能力只在发布时
 * 校验——允许先起草模板，待模型端点/Agent 节点就绪后再发布。</p>
 */
@Service
public class KnowledgeAnalysisTemplateService {

    private static final Pattern TEMPLATE_KEY = Pattern.compile("^[a-z0-9][a-z0-9-]{1,63}$");
    private static final Pattern STEP_KEY = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final int MAX_STEPS = 20;
    private static final int DEFAULT_TIMEOUT_SECONDS = 300;
    private static final int DEFAULT_MAX_ATTEMPTS = 1;
    private static final int MAX_CONFIG_CHARS = 200_000;

    /** 基础解析在分析链开始前即可提供的产物类型。 */
    private static final Set<String> BASELINE_INPUTS = Set.of(
            AnalysisContracts.INPUT_TEXT, AnalysisContracts.INPUT_OUTLINE,
            AnalysisContracts.INPUT_SECTIONS, AnalysisContracts.INPUT_STATIC_FIELDS);

    private final KnowledgeAnalysisTemplateRepository templates;
    private final KnowledgeAnalysisTemplateVersionRepository versions;
    private final KnowledgeAnalysisRunRepository runs;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgeAnalysisPluginRegistry registry;
    private final ObjectProvider<ModelEndpointProvider> endpointProvider;
    private final ObjectProvider<OneShotAgentRunner> runnerProvider;
    private final ObjectProvider<AgentNodeConnector> nodeConnector;
    private final ObjectMapper mapper;

    private final Object[] locks = new Object[64];

    public KnowledgeAnalysisTemplateService(KnowledgeAnalysisTemplateRepository templates,
                                            KnowledgeAnalysisTemplateVersionRepository versions,
                                            KnowledgeAnalysisRunRepository runs,
                                            KnowledgeBusinessDomainRepository domains,
                                            KnowledgeContentTypeRepository contentTypes,
                                            KnowledgeAnalysisPluginRegistry registry,
                                            ObjectProvider<ModelEndpointProvider> endpointProvider,
                                            ObjectProvider<OneShotAgentRunner> runnerProvider,
                                            ObjectProvider<AgentNodeConnector> nodeConnector,
                                            ObjectMapper mapper) {
        this.templates = templates;
        this.versions = versions;
        this.runs = runs;
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.registry = registry;
        this.endpointProvider = endpointProvider;
        this.runnerProvider = runnerProvider;
        this.nodeConnector = nodeConnector;
        this.mapper = mapper;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    // ---------------- 插件目录 ----------------

    public List<AnalysisPluginView> listPlugins() {
        List<KnowledgeAnalysisPlugin> all = registry.all();
        Map<String, String> latestVersion = new LinkedHashMap<>();
        for (KnowledgeAnalysisPlugin plugin : all) {
            latestVersion.merge(plugin.pluginId(), plugin.version(),
                    (a, b) -> compareVersion(a, b) >= 0 ? a : b);
        }
        List<AnalysisPluginView> views = new ArrayList<>();
        for (KnowledgeAnalysisPlugin plugin : all) {
            boolean latest = plugin.version().equals(latestVersion.get(plugin.pluginId()));
            views.add(new AnalysisPluginView(plugin.pluginId(), plugin.version(), plugin.type(), latest,
                    plugin.description(), plugin.configSchema().stream()
                    .map(KnowledgeAnalysisTemplateService::toView).toList(),
                    plugin.requiredInputs(), plugin.producedOutputs(), plugin.requiredPlugins(),
                    plugin.outputSchema()));
        }
        return views;
    }

    // ---------------- 模板查询 ----------------

    public List<AnalysisTemplateView> listTemplates() {
        return templates.findAllByOrderByUpdatedAtDesc().stream().map(this::toView).toList();
    }

    public AnalysisTemplateDetailView getTemplate(String templateId) {
        KnowledgeAnalysisTemplateEntity template = requireTemplate(templateId);
        List<AnalysisTemplateVersionView> versionViews = versions
                .findByTemplateIdOrderByVersionDesc(templateId).stream().map(this::toVersionView).toList();
        return new AnalysisTemplateDetailView(toView(template), versionViews);
    }

    public List<AnalysisTemplateVersionView> listVersions(String templateId) {
        requireTemplate(templateId);
        return versions.findByTemplateIdOrderByVersionDesc(templateId).stream()
                .map(this::toVersionView).toList();
    }

    // ---------------- 创建 / 版本化 ----------------

    /** 创建模板与首个草稿版本（version=1），一个事务内完成。 */
    @Transactional
    public AnalysisTemplateDetailView create(TemplateCreateRequest req, String actor) {
        if (req == null) {
            throw bad("请求体不能为空");
        }
        String templateKey = requireTemplateKey(req.templateKey());
        if (templates.findByTemplateKey(templateKey).isPresent()) {
            throw new DevMindException(ErrorCode.CONFLICT, "分析模板标识已存在: " + templateKey);
        }
        String name = trimToNull(req.name());
        if (name == null) {
            throw bad("模板名称不能为空");
        }
        if (name.length() > 200) {
            throw bad("模板名称不能超过 200 字符");
        }
        if (req.description() != null && req.description().length() > 1000) {
            throw bad("模板描述不能超过 1000 字符");
        }
        List<String> domainCodes = normalizeCodes(req.businessDomains(), "业务领域", true);
        List<String> typeCodes = normalizeCodes(req.contentTypes(), "内容类型", false);
        List<StepDefinition> steps = normalizeSteps(req.steps());

        Instant now = Instant.now();
        KnowledgeAnalysisTemplateEntity template = new KnowledgeAnalysisTemplateEntity();
        template.setId(KnowledgeIds.of("atpl"));
        template.setTemplateKey(templateKey);
        template.setName(name);
        template.setDescription(trimToNull(req.description()));
        template.setCreatedBy(actor);
        template.setCreatedAt(now);
        template.setUpdatedAt(now);
        templates.save(template);

        KnowledgeAnalysisTemplateVersionEntity version = new KnowledgeAnalysisTemplateVersionEntity();
        version.setId(KnowledgeIds.of("atv"));
        version.setTemplateId(template.getId());
        version.setTemplateKey(templateKey);
        version.setVersion(1);
        version.setBusinessDomainsJson(writeJson(domainCodes));
        version.setContentTypesJson(writeJson(typeCodes));
        version.setStepsJson(writeJson(steps));
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
        version.setCreatedBy(actor);
        version.setCreatedAt(now);
        versions.save(version);
        return getTemplate(template.getId());
    }

    /** 追加新版本草稿；版本号在模板条带锁内递增，避免并发撞唯一约束。 */
    public AnalysisTemplateVersionView createVersion(String templateId, TemplateVersionRequest req, String actor) {
        if (req == null) {
            throw bad("请求体不能为空");
        }
        KnowledgeAnalysisTemplateEntity template = requireTemplate(templateId);
        List<String> domainCodes = normalizeCodes(req.businessDomains(), "业务领域", true);
        List<String> typeCodes = normalizeCodes(req.contentTypes(), "内容类型", false);
        List<StepDefinition> steps = normalizeSteps(req.steps());
        String note = trimToNull(req.note());
        if (note != null && note.length() > 1000) {
            throw bad("版本说明不能超过 1000 字符");
        }
        synchronized (lock("template:" + templateId)) {
            int next = nextVersion(templateId);
            KnowledgeAnalysisTemplateVersionEntity version = new KnowledgeAnalysisTemplateVersionEntity();
            version.setId(KnowledgeIds.of("atv"));
            version.setTemplateId(templateId);
            version.setTemplateKey(template.getTemplateKey());
            version.setVersion(next);
            version.setBusinessDomainsJson(writeJson(domainCodes));
            version.setContentTypesJson(writeJson(typeCodes));
            version.setStepsJson(writeJson(steps));
            version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
            version.setNote(note);
            version.setCreatedBy(actor);
            version.setCreatedAt(Instant.now());
            versions.save(version);
            touchTemplate(template);
            return toVersionView(version);
        }
    }

    // ---------------- 发布 ----------------

    /**
     * 发布版本：结构校验（插件注册/依赖/输入类型）幂等可重复，执行端能力在发布时校验。
     * 已发布版本重复调用直接返回，不重复写发布人/时间。
     */
    public AnalysisTemplateVersionView publish(String versionId, PublishRequest req, String actor) {
        KnowledgeAnalysisTemplateVersionEntity version = versions.findById(versionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板版本不存在: " + versionId));
        if (KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
            return toVersionView(version);
        }
        if (KnowledgeAnalysisTemplateVersionEntity.STATUS_DISABLED.equals(version.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "已停用版本不可重新发布，请回退生成新的发布版本: " + version.getTemplateKey()
                            + " v" + version.getVersion());
        }
        List<StepDefinition> steps = readSteps(version);
        validateStructure(steps);
        validateExecutionEndpoints(steps);
        String note = req == null ? null : trimToNull(req.note());
        if (note != null && note.length() > 1000) {
            throw bad("版本说明不能超过 1000 字符");
        }
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
        version.setPublishedBy(actor);
        version.setPublishedAt(Instant.now());
        if (note != null) {
            version.setNote(note);
        }
        versions.save(version);
        templates.findById(version.getTemplateId()).ifPresent(this::touchTemplate);
        return toVersionView(version);
    }

    // ---------------- FR-16 停用 / 回退 / 删除 ----------------

    /** 停用已发布版本（幂等）；停用后推荐与选链自动回落到更低版本的已发布版本。 */
    public AnalysisTemplateVersionView disable(String versionId, String actor) {
        KnowledgeAnalysisTemplateVersionEntity version = requireVersion(versionId);
        if (KnowledgeAnalysisTemplateVersionEntity.STATUS_DISABLED.equals(version.getStatus())) {
            return toVersionView(version);
        }
        if (!KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "仅已发布版本可停用: "
                    + version.getTemplateKey() + " v" + version.getVersion() + "（" + version.getStatus() + "）");
        }
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_DISABLED);
        version.setDisabledBy(actor);
        version.setDisabledAt(Instant.now());
        versions.save(version);
        templates.findById(version.getTemplateId()).ifPresent(this::touchTemplate);
        return toVersionView(version);
    }

    /**
     * 回退：以非草稿历史版本的内容生成一个新的已发布版本；历史版本内容与状态不变。
     * 回退同样走发布校验（步骤依赖/输入类型/模型端点），失败不产生新版本。
     */
    public AnalysisTemplateVersionView rollback(String versionId, RollbackRequest req, String actor) {
        KnowledgeAnalysisTemplateVersionEntity source = requireVersion(versionId);
        if (KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT.equals(source.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "草稿版本不能作为回退目标: "
                    + source.getTemplateKey() + " v" + source.getVersion());
        }
        List<StepDefinition> steps = readSteps(source);
        validateStructure(steps);
        validateExecutionEndpoints(steps);
        String note = req == null ? null : trimToNull(req.note());
        if (note != null && note.length() > 1000) {
            throw bad("版本说明不能超过 1000 字符");
        }
        String rollbackNote = note == null
                ? "回退自 v" + source.getVersion()
                : note + "（回退自 v" + source.getVersion() + "）";
        synchronized (lock("template:" + source.getTemplateId())) {
            int next = nextVersion(source.getTemplateId());
            KnowledgeAnalysisTemplateVersionEntity version = new KnowledgeAnalysisTemplateVersionEntity();
            version.setId(KnowledgeIds.of("atv"));
            version.setTemplateId(source.getTemplateId());
            version.setTemplateKey(source.getTemplateKey());
            version.setVersion(next);
            version.setBusinessDomainsJson(source.getBusinessDomainsJson());
            version.setContentTypesJson(source.getContentTypesJson());
            version.setStepsJson(source.getStepsJson());
            version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
            version.setNote(rollbackNote);
            version.setCreatedBy(actor);
            version.setCreatedAt(Instant.now());
            version.setPublishedBy(actor);
            version.setPublishedAt(Instant.now());
            versions.save(version);
            templates.findById(version.getTemplateId()).ifPresent(this::touchTemplate);
            return toVersionView(version);
        }
    }

    /**
     * 删除版本：仅草稿/已停用版本可删；已发布版本是模板的启用版本，须先停用或回退，
     * 仍被排队/执行中分析任务引用的版本也不可删除（历史结果需要可追溯的版本快照）。
     */
    public void deleteVersion(String versionId) {
        KnowledgeAnalysisTemplateVersionEntity version = requireVersion(versionId);
        String label = version.getTemplateKey() + " v" + version.getVersion();
        if (KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "已发布版本为模板启用版本，请先停用或回退后再删除: " + label);
        }
        if (runs.existsByTemplateVersionIdAndStatusIn(versionId, List.of(
                KnowledgeAnalysisRunEntity.STATUS_QUEUED, KnowledgeAnalysisRunEntity.STATUS_RUNNING))) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "版本被运行中的分析任务引用，不能删除: " + label);
        }
        versions.delete(version);
        templates.findById(version.getTemplateId()).ifPresent(this::touchTemplate);
    }

    /**
     * FR-24 模板级删除：要求模板下不存在已发布版本（须先停用，保持「已发布不可删」语义），
     * 且任何版本不被排队/执行中的分析任务引用；满足条件时级联删除全部版本与模板行，
     * 整体事务包裹，部分失败回滚不留半删状态。历史已完成运行引用的版本快照随模板一并删除，
     * 与单版本删除口径一致（只挡 QUEUED/RUNNING）。
     */
    @Transactional
    public void deleteTemplate(String templateId) {
        KnowledgeAnalysisTemplateEntity template = requireTemplate(templateId);
        List<KnowledgeAnalysisTemplateVersionEntity> all =
                versions.findByTemplateIdOrderByVersionDesc(templateId);
        for (KnowledgeAnalysisTemplateVersionEntity version : all) {
            String label = template.getTemplateKey() + " v" + version.getVersion();
            if (KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED.equals(version.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "模板仍有已发布版本，请先停用后再删除模板: " + label);
            }
            if (runs.existsByTemplateVersionIdAndStatusIn(version.getId(), List.of(
                    KnowledgeAnalysisRunEntity.STATUS_QUEUED, KnowledgeAnalysisRunEntity.STATUS_RUNNING))) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "版本被运行中的分析任务引用，模板不能删除: " + label);
            }
        }
        all.forEach(versions::delete);
        templates.delete(template);
    }

    /**
     * 试跑差异：对比该版本与同模板当前启用版本（最高已发布版本）的范围与步骤。
     * 尚无已发布版本时只返回空差异（baseVersion 为空）。
     */
    public AnalysisTrialDiffView diffAgainstCurrent(String versionId) {
        KnowledgeAnalysisTemplateVersionEntity source = requireVersion(versionId);
        KnowledgeAnalysisTemplateVersionEntity base = versions
                .findFirstByTemplateIdAndStatusOrderByVersionDesc(source.getTemplateId(),
                        KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED)
                .orElse(null);
        if (base == null) {
            return new AnalysisTrialDiffView(null, null, null, false, false, List.of());
        }
        List<StepDefinition> sourceSteps = readSteps(source);
        List<StepDefinition> baseSteps = readSteps(base);
        Map<String, StepDefinition> baseByKey = new LinkedHashMap<>();
        for (StepDefinition step : baseSteps) {
            baseByKey.put(step.stepKey(), step);
        }
        Map<String, StepDefinition> sourceByKey = new LinkedHashMap<>();
        for (StepDefinition step : sourceSteps) {
            sourceByKey.put(step.stepKey(), step);
        }
        List<AnalysisTrialStepDiffView> steps = new ArrayList<>();
        for (StepDefinition step : sourceSteps) {
            StepDefinition old = baseByKey.get(step.stepKey());
            if (old == null) {
                steps.add(new AnalysisTrialStepDiffView(step.stepKey(), "ADDED", List.of()));
                continue;
            }
            List<String> changed = changedFields(old, step);
            steps.add(new AnalysisTrialStepDiffView(step.stepKey(),
                    changed.isEmpty() ? "UNCHANGED" : "CHANGED", changed));
        }
        for (StepDefinition step : baseSteps) {
            if (!sourceByKey.containsKey(step.stepKey())) {
                steps.add(new AnalysisTrialStepDiffView(step.stepKey(), "REMOVED", List.of()));
            }
        }
        boolean domainsChanged = !new HashSet<>(readStringList(source.getBusinessDomainsJson()))
                .equals(new HashSet<>(readStringList(base.getBusinessDomainsJson())));
        boolean typesChanged = !new HashSet<>(readStringList(source.getContentTypesJson()))
                .equals(new HashSet<>(readStringList(base.getContentTypesJson())));
        return new AnalysisTrialDiffView(base.getId(), base.getVersion(), base.getStatus(),
                domainsChanged, typesChanged, steps);
    }

    private static List<String> changedFields(StepDefinition base, StepDefinition source) {
        List<String> changed = new ArrayList<>();
        if (!Objects.equals(base.name(), source.name())) {
            changed.add("name");
        }
        if (base.order() != source.order()) {
            changed.add("order");
        }
        if (!Objects.equals(base.pluginId(), source.pluginId())) {
            changed.add("pluginId");
        }
        if (!Objects.equals(base.pluginVersion(), source.pluginVersion())) {
            changed.add("pluginVersion");
        }
        if (!Objects.equals(configOrEmpty(base), configOrEmpty(source))) {
            changed.add("config");
        }
        if (base.required() != source.required()) {
            changed.add("required");
        }
        if (base.timeoutSeconds() != source.timeoutSeconds()) {
            changed.add("timeoutSeconds");
        }
        if (base.maxAttempts() != source.maxAttempts()) {
            changed.add("maxAttempts");
        }
        if (!Objects.equals(base.aiRoute(), source.aiRoute())) {
            changed.add("aiRoute");
        }
        if (!Objects.equals(base.modelEndpointId(), source.modelEndpointId())) {
            changed.add("modelEndpointId");
        }
        return changed;
    }

    private static Map<String, String> configOrEmpty(StepDefinition step) {
        return step.config() == null ? Map.of() : step.config();
    }

    private int nextVersion(String templateId) {
        return versions.findFirstByTemplateIdOrderByVersionDesc(templateId)
                .map(v -> v.getVersion() + 1).orElse(1);
    }

    // ---------------- 步骤校验 ----------------

    private List<StepDefinition> normalizeSteps(List<AnalysisStepRequest> requests) {
        if (requests == null || requests.isEmpty()) {
            throw bad("分析模板至少需要一个步骤");
        }
        if (requests.size() > MAX_STEPS) {
            throw bad("分析模板步骤不能超过 " + MAX_STEPS + " 个");
        }
        Set<String> available = new HashSet<>(BASELINE_INPUTS);
        Set<String> seenStepKeys = new HashSet<>();
        Set<String> seenPlugins = new HashSet<>();
        List<StepDefinition> steps = new ArrayList<>();
        int order = 1;
        for (AnalysisStepRequest req : requests) {
            if (req == null) {
                throw bad("第 " + order + " 个步骤为空");
            }
            String stepKey = trimToNull(req.stepKey());
            if (stepKey == null || !STEP_KEY.matcher(stepKey).matches()) {
                throw bad("第 " + order + " 个步骤 stepKey 非法（小写字母/数字开头，允许 -_，≤64 字符）");
            }
            if (!seenStepKeys.add(stepKey)) {
                throw bad("步骤标识重复: " + stepKey);
            }
            KnowledgeAnalysisPlugin plugin = resolvePlugin(req.pluginId(), req.pluginVersion(), stepKey);
            Map<String, String> config = normalizeConfig(plugin, req.config(), stepKey);
            boolean required = req.required() == null || req.required();
            int timeout = req.timeoutSeconds() == null ? DEFAULT_TIMEOUT_SECONDS : req.timeoutSeconds();
            if (timeout < 10 || timeout > 3600) {
                throw bad("步骤 " + stepKey + " 超时须在 10~3600 秒");
            }
            int maxAttempts = req.maxAttempts() == null ? DEFAULT_MAX_ATTEMPTS : req.maxAttempts();
            if (maxAttempts < 1 || maxAttempts > 5) {
                throw bad("步骤 " + stepKey + " 最大尝试次数须在 1~5");
            }
            String aiRoute = normalizeAiRoute(plugin, req.aiRoute(), stepKey);
            if (AnalysisContracts.AI_ROUTE_RUNNER.equals(aiRoute) && req.modelEndpointId() != null) {
                throw bad("步骤 " + stepKey + " 使用 Agent Runner 路由，不能同时指定模型端点");
            }

            for (String input : plugin.requiredInputs()) {
                if (!available.contains(input)) {
                    throw bad("步骤 " + stepKey + " 需要输入 " + input
                            + "，但前序步骤未产出（发布校验不通过）");
                }
            }
            for (String dep : plugin.requiredPlugins()) {
                if (!seenPlugins.contains(dep)) {
                    throw bad("步骤 " + stepKey + " 依赖插件 " + dep + "，但该插件未出现在前序步骤");
                }
            }
            available.addAll(plugin.producedOutputs());
            seenPlugins.add(plugin.pluginId());

            String name = trimToNull(req.name());
            steps.add(new StepDefinition(stepKey, name == null ? plugin.pluginId() : name, order,
                    plugin.pluginId(), plugin.version(), config, required, timeout, maxAttempts,
                    aiRoute, req.modelEndpointId()));
            order++;
        }
        return steps;
    }

    /** 发布时再次校验结构：草稿创建后插件可能升级/移除。 */
    private void validateStructure(List<StepDefinition> steps) {
        if (steps.isEmpty()) {
            throw bad("分析模板版本没有步骤，不能发布");
        }
        Set<String> available = new HashSet<>(BASELINE_INPUTS);
        Set<String> seenStepKeys = new HashSet<>();
        Set<String> seenPlugins = new HashSet<>();
        int expectedOrder = 1;
        for (StepDefinition step : steps) {
            if (!seenStepKeys.add(step.stepKey())) {
                throw bad("步骤标识重复: " + step.stepKey());
            }
            if (step.order() != expectedOrder) {
                throw bad("步骤顺序不连续（" + step.stepKey() + " 期望序号 " + expectedOrder + "）");
            }
            expectedOrder++;
            KnowledgeAnalysisPlugin plugin = resolvePlugin(step.pluginId(), step.pluginVersion(), step.stepKey());
            for (String input : plugin.requiredInputs()) {
                if (!available.contains(input)) {
                    throw bad("步骤 " + step.stepKey() + " 需要输入 " + input + "，但前序步骤未产出");
                }
            }
            for (String dep : plugin.requiredPlugins()) {
                if (!seenPlugins.contains(dep)) {
                    throw bad("步骤 " + step.stepKey() + " 依赖插件 " + dep + "，但该插件未出现在前序步骤");
                }
            }
            available.addAll(plugin.producedOutputs());
            seenPlugins.add(plugin.pluginId());
        }
    }

    /**
     * AI 步骤发布时必须准备好对应执行端：MODEL 路由要能解析到可用的对话端点，RUNNER 路由要
     * 有 Runner 能力且平台默认 Agent 节点在线；缺失即发布失败，不静默降级。
     */
    private void validateExecutionEndpoints(List<StepDefinition> steps) {
        for (StepDefinition step : steps) {
            KnowledgeAnalysisPlugin plugin = resolvePlugin(step.pluginId(), step.pluginVersion(), step.stepKey());
            if (!AnalysisContracts.TYPE_AI.equals(plugin.type())) {
                continue;
            }
            if (AnalysisContracts.AI_ROUTE_RUNNER.equals(step.aiRoute())) {
                validateRunnerAvailable(step);
            } else {
                validateModelEndpoint(step);
            }
        }
    }

    private void validateModelEndpoint(StepDefinition step) {
        ModelEndpointProvider provider = endpointProvider.getIfAvailable();
        if (provider == null) {
            throw bad("步骤 " + step.stepKey() + " 为 AI 步骤，但平台未装配模型端点能力");
        }
        Optional<ModelEndpointView> endpoint = step.modelEndpointId() != null
                ? provider.activeEndpoint(step.modelEndpointId())
                : provider.defaultEndpoint(ModelEndpointView.KIND_CHAT);
        if (endpoint.isEmpty()) {
            throw bad(step.modelEndpointId() != null
                    ? "步骤 " + step.stepKey() + " 指定的模型端点不存在或已停用: " + step.modelEndpointId()
                    : "步骤 " + step.stepKey() + " 为 AI 步骤，但平台未配置默认对话模型端点");
        }
        if (!endpoint.get().chat()) {
            throw bad("步骤 " + step.stepKey() + " 指定的模型端点不是对话端点: "
                    + endpoint.get().id());
        }
    }

    /** FR-17：Runner 路由发布前校验执行能力装配与平台默认节点在线（one-shot 无项目路由）。 */
    private void validateRunnerAvailable(StepDefinition step) {
        if (runnerProvider.getIfAvailable() == null) {
            throw bad("步骤 " + step.stepKey() + " 使用 Agent Runner 路由，但平台未装配 Runner 执行能力");
        }
        AgentNodeConnector connector = nodeConnector.getIfAvailable();
        if (connector == null) {
            throw bad("步骤 " + step.stepKey() + " 使用 Agent Runner 路由，但平台未装配 Agent 节点能力");
        }
        String nodeId = connector.defaultNodeId();
        if (nodeId == null || nodeId.isBlank()) {
            throw bad("步骤 " + step.stepKey() + " 使用 Agent Runner 路由，但平台未配置默认 Agent 节点");
        }
        if (!connector.isOnline(nodeId)) {
            throw bad("步骤 " + step.stepKey() + " 使用 Agent Runner 路由，但默认 Agent 节点不在线: "
                    + nodeId);
        }
    }

    private KnowledgeAnalysisPlugin resolvePlugin(String pluginId, String pluginVersion, String stepKey) {
        String id = trimToNull(pluginId);
        if (id == null) {
            throw bad("步骤 " + stepKey + " 缺少 pluginId");
        }
        String version = trimToNull(pluginVersion);
        if (version == null) {
            return registry.findLatest(id).orElseThrow(() -> bad(
                    "步骤 " + stepKey + " 引用的分析插件未注册: " + id));
        }
        return registry.find(id, version).orElseThrow(() -> bad(
                "步骤 " + stepKey + " 引用的分析插件未注册: " + id + "@" + version));
    }

    private Map<String, String> normalizeConfig(KnowledgeAnalysisPlugin plugin, Map<String, String> raw,
                                                String stepKey) {
        Map<String, String> declared = new LinkedHashMap<>();
        for (AnalysisContracts.ConfigField field : plugin.configSchema()) {
            declared.put(field.key(), field.type());
        }
        Map<String, String> config = new LinkedHashMap<>();
        int total = 0;
        if (raw != null) {
            for (Map.Entry<String, String> entry : raw.entrySet()) {
                String key = trimToNull(entry.getKey());
                if (key == null) {
                    continue;
                }
                if (!declared.containsKey(key)) {
                    throw bad("步骤 " + stepKey + " 出现插件未声明的配置项: " + key);
                }
                String value = entry.getValue();
                if (value == null) {
                    continue;
                }
                total += value.length();
                if (total > MAX_CONFIG_CHARS) {
                    throw bad("步骤 " + stepKey + " 配置过大（超过 " + MAX_CONFIG_CHARS + " 字符）");
                }
                config.put(key, value);
            }
        }
        for (AnalysisContracts.ConfigField field : plugin.configSchema()) {
            if (field.required()) {
                String value = config.get(field.key());
                if (value == null || value.isBlank()) {
                    throw bad("步骤 " + stepKey + " 缺少必填配置: " + field.label());
                }
            }
        }
        return config;
    }

    private String normalizeAiRoute(KnowledgeAnalysisPlugin plugin, String raw, String stepKey) {
        if (!AnalysisContracts.TYPE_AI.equals(plugin.type())) {
            return null;
        }
        String route = trimToNull(raw);
        route = route == null ? AnalysisContracts.AI_ROUTE_MODEL : route.toUpperCase();
        if (!AnalysisContracts.AI_ROUTE_MODEL.equals(route)
                && !AnalysisContracts.AI_ROUTE_RUNNER.equals(route)) {
            throw bad("步骤 " + stepKey + " 的 AI 执行路由 " + route
                    + " 不受支持（仅支持模型直连 MODEL / Agent Runner RUNNER）");
        }
        return route;
    }

    // ---------------- 分类编码 ----------------

    private List<String> normalizeCodes(List<String> codes, String label, boolean domain) {
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        if (codes != null) {
            for (String raw : codes) {
                String code = trimToNull(raw);
                if (code == null) {
                    continue;
                }
                if (!unique.add(code)) {
                    continue;
                }
                if (domain) {
                    KnowledgeBusinessDomainEntity entity = domains.findById(code).orElse(null);
                    if (entity == null || !KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(entity.getStatus())) {
                        throw bad("业务领域编码不存在或已停用: " + code);
                    }
                } else {
                    KnowledgeContentTypeEntity entity = contentTypes.findById(code).orElse(null);
                    if (entity == null || !KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(entity.getStatus())) {
                        throw bad("内容类型编码不存在或已停用: " + code);
                    }
                }
            }
        }
        return new ArrayList<>(unique);
    }

    // ---------------- 视图装配 ----------------

    private AnalysisTemplateView toView(KnowledgeAnalysisTemplateEntity template) {
        int latestVersion = versions.findFirstByTemplateIdOrderByVersionDesc(template.getId())
                .map(KnowledgeAnalysisTemplateVersionEntity::getVersion).orElse(0);
        Integer publishedVersion = versions.findFirstByTemplateIdAndStatusOrderByVersionDesc(
                        template.getId(), KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED)
                .map(KnowledgeAnalysisTemplateVersionEntity::getVersion).orElse(null);
        return new AnalysisTemplateView(template.getId(), template.getTemplateKey(), template.getName(),
                template.getDescription(), template.getCreatedBy(), template.getCreatedAt(),
                template.getUpdatedAt(), latestVersion, publishedVersion);
    }

    private AnalysisTemplateVersionView toVersionView(KnowledgeAnalysisTemplateVersionEntity version) {
        List<AnalysisStepView> stepViews = readSteps(version).stream()
                .map(step -> new AnalysisStepView(step.stepKey(), step.name(), step.order(),
                        step.pluginId(), step.pluginVersion(), pluginType(step.pluginId(), step.pluginVersion()),
                        step.config(), step.required(), step.timeoutSeconds(), step.maxAttempts(),
                        step.aiRoute(), step.modelEndpointId()))
                .toList();
        return new AnalysisTemplateVersionView(version.getId(), version.getTemplateId(),
                version.getTemplateKey(), version.getVersion(), version.getStatus(),
                readStringList(version.getBusinessDomainsJson()), readStringList(version.getContentTypesJson()),
                stepViews, version.getNote(), version.getCreatedBy(), version.getCreatedAt(),
                version.getPublishedBy(), version.getPublishedAt(),
                version.getDisabledBy(), version.getDisabledAt());
    }

    private String pluginType(String pluginId, String pluginVersion) {
        return registry.find(pluginId, pluginVersion)
                .map(KnowledgeAnalysisPlugin::type).orElse("MISSING");
    }

    private static ConfigFieldView toView(AnalysisContracts.ConfigField field) {
        return new ConfigFieldView(field.key(), field.label(), field.type(), field.required(),
                field.defaultValue(), field.placeholder(), field.options());
    }

    // ---------------- 持久化 JSON ----------------

    private KnowledgeAnalysisTemplateEntity requireTemplate(String templateId) {
        return templates.findById(templateId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "分析模板不存在: " + templateId));
    }

    private KnowledgeAnalysisTemplateVersionEntity requireVersion(String versionId) {
        return versions.findById(versionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "分析模板版本不存在: " + versionId));
    }

    private void touchTemplate(KnowledgeAnalysisTemplateEntity template) {
        template.setUpdatedAt(Instant.now());
        templates.save(template);
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "分析模板序列化失败: " + e.getMessage(), e);
        }
    }

    /** FR-11 任务固化：读取模板版本的步骤定义（已发布版本内容在发布后不可变）。 */
    public List<StepDefinition> stepsOf(KnowledgeAnalysisTemplateVersionEntity version) {
        return readSteps(version);
    }

    private List<StepDefinition> readSteps(KnowledgeAnalysisTemplateVersionEntity version) {
        String json = version.getStepsJson();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL,
                    "分析模板步骤数据损坏: " + version.getId() + " (" + e.getMessage() + ")", e);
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

    private static String requireTemplateKey(String raw) {
        String key = trimToNull(raw);
        if (key == null || !TEMPLATE_KEY.matcher(key).matches()) {
            throw bad("模板标识非法（小写字母/数字开头，允许连字符，2~64 字符）: " + raw);
        }
        return key;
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

    private Object lock(String key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    private static int compareVersion(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parseInt(pa[i]) : 0;
            int vb = i < pb.length ? parseInt(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return a.compareTo(b);
    }

    private static int parseInt(String segment) {
        try {
            return Integer.parseInt(segment.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 模板步骤定义（服务层内部记录，直接序列化进 steps_json）。
     * 字段顺序稳定，便于人工排查与 M3 回退/试跑复用。
     */
    public record StepDefinition(String stepKey, String name, int order, String pluginId,
                                  String pluginVersion, Map<String, String> config, boolean required,
                                  int timeoutSeconds, int maxAttempts, String aiRoute,
                                  Long modelEndpointId) {
    }
}
