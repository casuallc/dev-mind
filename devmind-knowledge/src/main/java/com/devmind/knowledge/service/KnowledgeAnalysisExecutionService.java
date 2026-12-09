package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.plugin.AnalysisContracts;
import com.devmind.knowledge.plugin.AnalysisStepInput;
import com.devmind.knowledge.plugin.AnalysisStepResult;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPlugin;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPluginRegistry;
import com.devmind.knowledge.plugin.KnowledgeAnalysisStepExecutor;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisStepRunRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskOptions;
import com.devmind.task.api.TaskSubmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * CAP-119 FR-12 分析任务编排：按步骤顺序执行，逐步持久化输入指纹、产物、状态、尝试次数与
 * 失败原因；必要步骤失败即暂停后续步骤（记 SKIPPED 与理由），非必要步骤失败跳过并记录；
 * 同任务重试复用指纹一致的成功步骤。调度复用 devmind-task（type=knowledge.analysis），
 * 不建第二套任务表。
 *
 * <p>FR-18 输入指纹与受影响重算：指纹覆盖资料修订与内容摘要、授权输入的范围与敏感级、
 * 插件/提示词/模板版本、步骤配置、AI 端点/模型、基础解析与上游产物哈希；全部分项一致才
 * 复用（同任务重试与本资料修订的历史成功步骤均可复用），任一分项变化即重新执行并在步骤上
 * 记录失效原因（权限变化即使内容未变也失效）。</p>
 *
 * <p>任务在创建/重试事务提交后异步派发；未装配 TaskSubmitter（单元测试）时只登记不派发。</p>
 */
@Service
public class KnowledgeAnalysisExecutionService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAnalysisExecutionService.class);

    public static final String TASK_TYPE = "knowledge.analysis";
    private static final long MIN_TASK_TIMEOUT_MS = 60 * 1000L;
    private static final long MAX_TASK_TIMEOUT_MS = 2 * 60 * 60 * 1000L;
    private static final int ERROR_CLIP = 2000;

    /** FR-18 分项输入标签（顺序即失效原因的展示顺序）。 */
    private static final Map<String, String> FINGERPRINT_LABELS;

    static {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("revisions", "资料修订或内容摘要");
        labels.put("authorization", "授权范围或敏感级");
        labels.put("plugin", "插件版本");
        labels.put("promptVersion", "提示词版本");
        labels.put("template", "模板版本");
        labels.put("config", "步骤配置");
        labels.put("ai", "AI 端点或模型");
        labels.put("base", "基础解析产物");
        labels.put("upstream", "上游产物");
        FINGERPRINT_LABELS = Collections.unmodifiableMap(labels);
    }

    private final KnowledgeAnalysisRunRepository runs;
    private final KnowledgeAnalysisStepRunRepository stepRuns;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeArtifactService artifactService;
    private final KnowledgeAnalysisPluginRegistry registry;
    private final ObjectProvider<TaskSubmitter> taskSubmitter;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeClassificationSuggestionService classificationSuggestions;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisExecutionService(KnowledgeAnalysisRunRepository runs,
                                             KnowledgeAnalysisStepRunRepository stepRuns,
                                             KnowledgeMaterialRevisionRepository revisions,
                                             KnowledgeMaterialRepository materials,
                                             KnowledgeArtifactService artifactService,
                                             KnowledgeAnalysisPluginRegistry registry,
                                             ObjectProvider<TaskSubmitter> taskSubmitter,
                                             KnowledgeAuthorizationService authorization,
                                             KnowledgeClassificationSuggestionService classificationSuggestions,
                                             ObjectMapper mapper) {
        this.runs = runs;
        this.stepRuns = stepRuns;
        this.revisions = revisions;
        this.materials = materials;
        this.artifactService = artifactService;
        this.registry = registry;
        this.taskSubmitter = taskSubmitter;
        this.authorization = authorization;
        this.classificationSuggestions = classificationSuggestions;
        this.mapper = mapper;
    }

    // ---------------- 派发 ----------------

    /**
     * 事务提交后异步派发；无事务上下文（单测）立即派发。
     * <p>afterCommit 阶段原事务资源尚未清理，直接调用 TaskSubmitter.submit 会让 save
     * 落到已提交事务绑定的 EntityManager 上而不刷库（任务行静默丢失、运行恒 QUEUED），
     * 必须换线程用独立事务提交。</p>
     */
    public void scheduleAfterCommit(String runId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    Thread.startVirtualThread(() -> dispatch(runId));
                }
            });
        } else {
            dispatch(runId);
        }
    }

    private void dispatch(String runId) {
        TaskSubmitter submitter = taskSubmitter.getIfAvailable();
        if (submitter == null) {
            log.warn("未装配 TaskSubmitter，分析任务只登记不派发: runId={}", runId);
            return;
        }
        try {
            submitter.submit(TASK_TYPE, mapper.writeValueAsString(Map.of("runId", runId)),
                    TaskOptions.builder()
                            .name("知识分析任务 " + runId)
                            .retryMaxAttempts(1)
                            .timeoutMs(taskTimeout(runId))
                            .build());
        } catch (RuntimeException e) {
            log.error("分析任务派发失败: runId={} err={}", runId, e.getMessage());
            runs.findById(runId).ifPresent(run -> {
                run.setStatus(KnowledgeAnalysisRunEntity.STATUS_FAILED);
                run.setError(clip("分析任务派发失败: " + e.getMessage()));
                run.setFinishedAt(Instant.now());
                runs.save(run);
            });
        }
    }

    /** 任务超时按步骤快照累加（超时×尝试次数）+ 60s；无步骤按最小超时。 */
    private long taskTimeout(String runId) {
        long total = 0;
        for (KnowledgeAnalysisStepRunEntity step : stepRuns.findByRunIdOrderByStepOrderAsc(runId)) {
            long perStep = Math.max(1, step.getTimeoutSeconds()) * 1000L;
            total += perStep * Math.max(1, step.getMaxAttempts());
        }
        return Math.min(MAX_TASK_TIMEOUT_MS, Math.max(MIN_TASK_TIMEOUT_MS, total + 60_000L));
    }

    // ---------------- 执行 ----------------

    /**
     * 执行分析运行：终态直接返回（幂等）；逐步骤执行并落库。必要步骤失败、取消或超时
     * 时余下步骤记 SKIPPED 并落运行 FAILED，最后以 NonRetryableTaskException 结束任务。
     */
    public void executeRun(String runId, TaskContext ctx) {
        KnowledgeAnalysisRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new NonRetryableTaskException("分析任务不存在: " + runId));
        if (terminal(run.getStatus())) {
            return;
        }
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_RUNNING);
        if (run.getStartedAt() == null) {
            run.setStartedAt(Instant.now());
        }
        run.setError(null);
        run.setFinishedAt(null);
        runs.save(run);

        RunInputs inputs;
        try {
            inputs = loadInputs(run);
        } catch (NonRetryableTaskException e) {
            failRun(run, e.getMessage());
            throw e;
        }
        KnowledgeMaterialRevisionEntity revision = inputs.primary();
        KnowledgeArtifactEntity base = artifactService.latestReadable(revision.getId()).orElse(null);

        List<KnowledgeAnalysisStepRunEntity> steps = stepRuns.findByRunIdOrderByStepOrderAsc(runId);
        Map<String, Object> outputs = new LinkedHashMap<>();
        String failure = null;
        int failureIndex = -1;

        for (int i = 0; i < steps.size(); i++) {
            KnowledgeAnalysisStepRunEntity step = steps.get(i);
            if (cancelled(ctx)) {
                failure = "分析任务被取消或超时中断";
                failureIndex = i;
                break;
            }
            if (KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED.equals(step.getStatus())) {
                // FR-18：成功步骤也要重新核对分项输入，任一分项（含权限）变化即失效重算
                StepFingerprint fp = fingerprintOf(run, inputs, step, outputs);
                if (fp.value().equals(step.getInputFingerprint())) {
                    Map<String, Object> reused = reuseSucceeded(step);
                    if (reused != null) {
                        outputs.putAll(reused);
                        continue;
                    }
                    step.setInvalidatedReason("此前产物缺失，重新执行");
                } else {
                    String reason = invalidationReason(run, step, fp.inputsJson());
                    if (reason == null && step.getInputFingerprint() == null) {
                        reason = "缺少历史输入指纹记录，重新执行";
                    }
                    step.setInvalidatedReason(reason);
                }
                step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
                step.setArtifactId(null);
            }
            // 上一次运行遗留的 SKIPPED（必要步骤失败后的暂停）在重试时已由 retry 复位，
            // 这里保留跳过语义，避免绕开失败依赖继续执行。
            if (KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED.equals(step.getStatus())) {
                continue;
            }

            StepOutcome outcome = executeStep(step, run, inputs, base, outputs, ctx);
            if (outcome.ok()) {
                outputs.putAll(outcome.outputs());
                continue;
            }
            if (step.isRequired()) {
                failure = "必要步骤「" + label(step) + "」失败: " + outcome.error();
                failureIndex = i;
                break;
            }
            step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED);
            step.setError(clip("非必要步骤执行失败: " + outcome.error()));
            step.setFinishedAt(Instant.now());
            stepRuns.save(step);
            log.info("知识分析非必要步骤跳过: runId={} step={} err={}",
                    runId, step.getStepKey(), outcome.error());
        }

        if (failure != null) {
            skipRemaining(steps, failureIndex,
                    failureIndex >= 0 && failureIndex < steps.size()
                            ? "前序步骤失败或任务中断: " + label(steps.get(failureIndex)) : failure);
            failRun(run, failure);
            throw new NonRetryableTaskException(failure);
        }
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
        run.setError(null);
        run.setFinishedAt(Instant.now());
        runs.save(run);
        log.info("知识分析运行结束: runId={} status=SUCCEEDED steps={}", runId, steps.size());
    }

    /** 步骤执行（含同任务重试）；返回失败原因，成功步骤落产物与状态。 */
    private StepOutcome executeStep(KnowledgeAnalysisStepRunEntity step,
                                    KnowledgeAnalysisRunEntity run,
                                    RunInputs inputs,
                                    KnowledgeArtifactEntity base,
                                    Map<String, Object> outputs,
                                    TaskContext ctx) {
        KnowledgeAnalysisPlugin plugin = registry.find(step.getPluginId(), step.getPluginVersion())
                .orElse(null);
        if (plugin == null) {
            return markFailed(step, "分析插件版本未注册: "
                    + step.getPluginId() + "@" + step.getPluginVersion() + "（模板部署后插件被移除）");
        }
        if (!(plugin instanceof KnowledgeAnalysisStepExecutor executor)) {
            return markFailed(step, "插件未提供执行器: " + step.getPluginId() + "@"
                    + step.getPluginVersion());
        }
        KnowledgeMaterialRevisionEntity revision = inputs.primary();
        if (base == null) {
            return markFailed(step, "缺少基础解析产物（正文/目录），请先重试解析再重跑分析");
        }

        List<Map<String, Object>> outline;
        try {
            outline = parseOutline(base.getOutlineJson());
        } catch (RuntimeException e) {
            return markFailed(step, "基础解析目录损坏，无法执行: " + e.getMessage());
        }
        AnalysisStepInput input = new AnalysisStepInput(revision.getId(), revision.getMaterialId(),
                revision.getTitle(), revision.getFormat(), base.getBody(), outline,
                staticFields(revision), step.getAiRoute(), step.getModelEndpointId(),
                step.getTimeoutSeconds(), readMap(step.getConfigJson()), inputs.materials(),
                new LinkedHashMap<>(outputs));
        StepFingerprint fingerprint = fingerprintOf(run, inputs, step, outputs);

        // FR-18：指纹完全一致的历史成功步骤直接复用，不再执行插件
        Map<String, Object> reused = reusePriorStep(run, inputs, revision, step, fingerprint);
        if (reused != null) {
            return StepOutcome.ok(reused);
        }

        step.setInvalidatedReason(invalidationReason(run, step, fingerprint.inputsJson()));
        step.setFingerprintInputsJson(fingerprint.inputsJson());
        step.setReuseSourceStepRunId(null);
        step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_RUNNING);
        step.setInputFingerprint(fingerprint.value());
        step.setError(null);
        step.setStartedAt(Instant.now());
        step.setFinishedAt(null);
        stepRuns.save(step);

        // attempts 跨重试累计（仅用于展示/审计），每次执行按 maxAttempts 重新给满预算；
        // 否则重试时累计值已等于上限，循环一次都不跑就误判「步骤未执行」。
        int attempts = Math.max(0, step.getAttempts());
        int maxAttempts = Math.max(1, step.getMaxAttempts());
        String lastError = "步骤未执行";
        for (int round = 0; round < maxAttempts; round++) {
            if (cancelled(ctx)) {
                return markFailed(step, "分析任务被取消或超时中断");
            }
            attempts++;
            step.setAttempts(attempts);
            stepRuns.save(step);
            try {
                AnalysisStepResult result = executor.execute(input);
                Map<String, Object> parsed = parseObject(result.body());
                // FR-14：产物落库前重新校验授权，权限收回后不得落盘
                verifyReadable(run, inputs);
                KnowledgeArtifactEntity artifact = artifactService.recordStepOutput(
                        revision, step.getId(), attempts, result.body(), fingerprint.value());
                step.setArtifactId(artifact.getId());
                // FR-13：AI 步骤记录实际调用的端点/模型/参数，结构化步骤为空
                step.setAiEndpointId(result.aiEndpointId());
                step.setAiModel(result.aiModel());
                step.setAiParamsJson(result.aiParams());
                // FR-17：Runner 后端的 one-shot 会话 ID 落步骤快照（模型直连为空）
                step.setAiSessionId(result.aiSessionId());
                step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
                step.setError(null);
                step.setFinishedAt(Instant.now());
                Map<String, Object> out = new LinkedHashMap<>();
                if (result.outputs() != null) {
                    out.putAll(result.outputs());
                }
                if (out.isEmpty()) {
                    out.put(AnalysisContracts.OUTPUT_ANALYSIS, parsed);
                    for (String type : plugin.producedOutputs()) {
                        out.putIfAbsent(type, parsed);
                    }
                }
                // FR-18：按输出类型保存产物，供下游指纹与后续任务复用
                step.setOutputsJson(canonicalJson(out));
                stepRuns.save(step);
                recordSuggestions(revision, result.outputs());
                return StepOutcome.ok(out);
            } catch (RuntimeException e) {
                lastError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                step.setError(clip(lastError));
                stepRuns.save(step);
                log.warn("知识分析步骤尝试失败: runId={} step={} attempt={}/{} err={}",
                        step.getRunId(), step.getStepKey(), round + 1, maxAttempts, lastError);
            }
        }
        step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        step.setFinishedAt(Instant.now());
        stepRuns.save(step);
        return StepOutcome.fail(lastError + "（已尝试 " + attempts + " 次）");
    }

    /** 复用已完成步骤：指纹一致且产物存在时返回该步骤保存的输出映射。 */
    private Map<String, Object> reuseSucceeded(KnowledgeAnalysisStepRunEntity step) {
        KnowledgeArtifactEntity artifact = step.getArtifactId() == null ? null
                : artifactService.stepArtifact(step.getId()).orElse(null);
        if (artifact == null) {
            return null;
        }
        try {
            Map<String, Object> out = outputsOf(step, artifact);
            log.info("知识分析步骤复用: runId={} step={} artifact={}",
                    step.getRunId(), step.getStepKey(), artifact.getId());
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * FR-18 跨任务复用：按输入指纹查找最近的成功步骤；产物存在时复制产物与执行快照到当前步骤，
     * 不执行插件、不计尝试次数。目标步骤记录复用来源便于追溯。
     */
    private Map<String, Object> reusePriorStep(KnowledgeAnalysisRunEntity run, RunInputs inputs,
                                               KnowledgeMaterialRevisionEntity revision,
                                               KnowledgeAnalysisStepRunEntity step,
                                               StepFingerprint fingerprint) {
        List<KnowledgeAnalysisStepRunEntity> candidates =
                stepRuns.findTop5ByInputFingerprintAndStatusOrderByFinishedAtDesc(
                        fingerprint.value(), KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        for (KnowledgeAnalysisStepRunEntity candidate : candidates) {
            if (candidate.getId().equals(step.getId())) {
                continue;
            }
            KnowledgeArtifactEntity artifact = artifactService.stepArtifact(candidate.getId())
                    .orElse(null);
            if (artifact == null) {
                continue;
            }
            try {
                // 复用同样会在本任务下新落一份产物，落库前重新校验授权
                verifyReadable(run, inputs);
            } catch (RuntimeException e) {
                log.warn("知识分析复用前权限校验失败，改为重新执行: runId={} step={} err={}",
                        run.getId(), step.getStepKey(), e.getMessage());
                return null;
            }
            KnowledgeArtifactEntity copied = artifactService.recordStepOutput(revision, step.getId(),
                    Math.max(0, step.getAttempts()), artifact.getBody(), fingerprint.value());
            step.setArtifactId(copied.getId());
            step.setAiEndpointId(candidate.getAiEndpointId());
            step.setAiModel(candidate.getAiModel());
            step.setAiParamsJson(candidate.getAiParamsJson());
            step.setAiSessionId(candidate.getAiSessionId());
            step.setOutputsJson(candidate.getOutputsJson());
            step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
            step.setInputFingerprint(fingerprint.value());
            step.setFingerprintInputsJson(fingerprint.inputsJson());
            step.setReuseSourceStepRunId(candidate.getId());
            step.setInvalidatedReason(null);
            step.setError(null);
            Instant now = Instant.now();
            if (step.getStartedAt() == null) {
                step.setStartedAt(now);
            }
            step.setFinishedAt(now);
            stepRuns.save(step);
            log.info("知识分析步骤跨任务复用: runId={} step={} source={} artifact={}",
                    run.getId(), step.getStepKey(), candidate.getId(), copied.getId());
            return outputsOf(step, copied);
        }
        return null;
    }

    /** 步骤输出映射：优先取 FR-18 保存的 outputs_json，旧数据按插件输出类型以整份正文重建。 */
    private Map<String, Object> outputsOf(KnowledgeAnalysisStepRunEntity step,
                                          KnowledgeArtifactEntity artifact) {
        if (step.getOutputsJson() != null && !step.getOutputsJson().isBlank()) {
            return parseObject(step.getOutputsJson());
        }
        Map<String, Object> parsed = parseObject(artifact.getBody());
        Map<String, Object> out = new LinkedHashMap<>();
        registry.find(step.getPluginId(), step.getPluginVersion()).ifPresentOrElse(plugin -> {
            for (String type : plugin.producedOutputs()) {
                out.put(type, parsed);
            }
        }, () -> out.put(AnalysisContracts.OUTPUT_ANALYSIS, parsed));
        return out;
    }

    private StepOutcome markFailed(KnowledgeAnalysisStepRunEntity step, String error) {
        step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        step.setError(clip(error));
        step.setFinishedAt(Instant.now());
        stepRuns.save(step);
        return StepOutcome.fail(error);
    }

    private void skipRemaining(List<KnowledgeAnalysisStepRunEntity> steps, int failedIndex, String reason) {
        for (int i = Math.max(0, failedIndex + 1); i < steps.size(); i++) {
            KnowledgeAnalysisStepRunEntity step = steps.get(i);
            if (KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED.equals(step.getStatus())) {
                continue;
            }
            step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED);
            step.setError(clip(reason));
            if (step.getFinishedAt() == null) {
                step.setFinishedAt(Instant.now());
            }
            stepRuns.save(step);
        }
    }

    private void failRun(KnowledgeAnalysisRunEntity run, String error) {
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_FAILED);
        run.setError(clip(error));
        run.setFinishedAt(Instant.now());
        runs.save(run);
    }

    // ---------------- 工具 ----------------

    private static boolean terminal(String status) {
        return KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED.equals(status)
                || KnowledgeAnalysisRunEntity.STATUS_FAILED.equals(status)
                || KnowledgeAnalysisRunEntity.STATUS_SKIPPED.equals(status);
    }

    private static boolean cancelled(TaskContext ctx) {
        return ctx != null && ctx.isCancelled();
    }

    private static String label(KnowledgeAnalysisStepRunEntity step) {
        return step.getName() == null || step.getName().isBlank() ? step.getStepKey() : step.getName();
    }

    private Map<String, String> staticFields(KnowledgeMaterialRevisionEntity revision) {
        Map<String, String> fields = new LinkedHashMap<>();
        put(fields, "title", revision.getTitle());
        put(fields, "format", revision.getFormat());
        put(fields, "sourceUrl", revision.getSourceUrl());
        put(fields, "contentDigest", revision.getContentDigest());
        fields.put("revisionNo", String.valueOf(revision.getRevisionNo()));
        return fields;
    }

    private static void put(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank()) {
            map.put(key, value);
        }
    }

    /**
     * FR-18 输入指纹：分项输入规范化为 JSON 后取 SHA-256；任一分项变化即整体失效。
     * 分项覆盖资料修订/内容摘要、授权范围与敏感级、插件/提示词/模板版本、步骤配置、
     * AI 端点/模型、基础解析产物与上游产物哈希。
     */
    private StepFingerprint fingerprintOf(KnowledgeAnalysisRunEntity run, RunInputs inputs,
                                          KnowledgeAnalysisStepRunEntity step,
                                          Map<String, Object> outputs) {
        KnowledgeAnalysisPlugin plugin = registry.find(step.getPluginId(), step.getPluginVersion())
                .orElse(null);
        Map<String, Object> parts = new LinkedHashMap<>();

        List<Map<String, Object>> revisionParts = new ArrayList<>();
        for (String id : inputs.revisionIds()) {
            KnowledgeMaterialRevisionEntity revision = revisionOf(inputs, id);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("revisionId", id);
            row.put("contentDigest", revision == null ? "missing"
                    : revision.getContentDigest() == null ? id : revision.getContentDigest());
            revisionParts.add(row);
        }
        parts.put("revisions", revisionParts);

        Map<String, Object> authorization = new LinkedHashMap<>();
        authorization.put("actor", run.getCreatedBy() == null ? "" : run.getCreatedBy());
        List<Map<String, Object>> scope = new ArrayList<>();
        for (String id : inputs.revisionIds()) {
            KnowledgeMaterialRevisionEntity revision = revisionOf(inputs, id);
            KnowledgeMaterialEntity material = revision == null ? null
                    : materials.findById(revision.getMaterialId()).orElse(null);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("revisionId", id);
            row.put("accessMode", material == null || material.getAccessMode() == null
                    ? "UNKNOWN" : material.getAccessMode());
            row.put("sensitivity", material == null || material.getSensitivity() == null
                    ? "UNKNOWN" : material.getSensitivity());
            row.put("projectId", material == null || material.getProjectId() == null
                    ? "" : material.getProjectId());
            scope.add(row);
        }
        authorization.put("scope", scope);
        parts.put("authorization", authorization);

        parts.put("plugin", step.getPluginId() + '@' + step.getPluginVersion());
        parts.put("promptVersion", plugin == null ? "" : plugin.promptVersion());
        parts.put("template", run.getTemplateVersionId() != null ? run.getTemplateVersionId()
                : (run.getTemplateKey() == null ? "" : run.getTemplateKey()) + '@'
                + (run.getTemplateVersion() == null ? "" : run.getTemplateVersion()));
        parts.put("config", new TreeMap<>(readMap(step.getConfigJson())));
        parts.put("ai", plugin == null ? "" : plugin.executionComponent(step.getAiRoute(),
                step.getModelEndpointId()));
        parts.put("base", baseDigest(inputs.materials()));
        parts.put("upstream", sha256(canonicalJson(outputs)));

        String inputsJson = canonicalJson(parts);
        return new StepFingerprint(sha256(inputsJson), inputsJson);
    }

    /** 基础解析产物哈希：各授权修订的正文摘要/目录/解析错误（解析器升级或重解析都会变化）。 */
    private String baseDigest(List<AnalysisStepInput.MaterialInput> materialInputs) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AnalysisStepInput.MaterialInput material : materialInputs) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("revisionId", material.revisionId());
            row.put("parseError", material.parseError());
            row.put("textDigest", sha256(material.text() == null ? "" : material.text()));
            row.put("outline", material.outline());
            rows.add(row);
        }
        return sha256(canonicalJson(rows));
    }

    /**
     * FR-18 失效原因：优先与当前步骤上一次执行的分项输入比对；没有则与同一资料修订、同一
     * 步骤最近一次执行比对。返回中文原因标签；无法比对出变化时给出通用原因，无历史返回 null。
     */
    private String invalidationReason(KnowledgeAnalysisRunEntity run,
                                      KnowledgeAnalysisStepRunEntity step,
                                      String currentInputsJson) {
        String previous = step.getFingerprintInputsJson();
        if (previous != null && previous.equals(currentInputsJson)) {
            // 本次失效后的重试：沿用首次失效原因，避免被重试覆盖
            return step.getInvalidatedReason();
        }
        if (previous == null || previous.isBlank()) {
            KnowledgeAnalysisStepRunEntity prior = stepRuns.findPriorExecutions(
                            run.getRevisionId(), step.getStepKey(), step.getId(), PageRequest.of(0, 1))
                    .stream().findFirst().orElse(null);
            if (prior == null) {
                return null;
            }
            previous = prior.getFingerprintInputsJson();
            if (previous == null || previous.isBlank()) {
                return "输入指纹与上一次执行不一致，重新执行";
            }
        }
        return describeChanges(previous, currentInputsJson);
    }

    private String describeChanges(String previousInputsJson, String currentInputsJson) {
        Map<String, Object> before;
        Map<String, Object> after;
        try {
            before = parseObject(previousInputsJson);
            after = parseObject(currentInputsJson);
        } catch (RuntimeException e) {
            return "输入指纹变化，重新执行";
        }
        List<String> changed = new ArrayList<>();
        for (Map.Entry<String, String> entry : FINGERPRINT_LABELS.entrySet()) {
            Object oldValue = before.get(entry.getKey());
            Object newValue = after.get(entry.getKey());
            if (!Objects.equals(canonicalJson(oldValue), canonicalJson(newValue))) {
                changed.add(entry.getValue());
            }
        }
        if (changed.isEmpty()) {
            return "输入指纹变化，重新执行";
        }
        return "输入指纹变化（" + String.join("、", changed) + "），重新执行";
    }

    private static KnowledgeMaterialRevisionEntity revisionOf(RunInputs inputs, String revisionId) {
        return inputs.revisions().stream()
                .filter(r -> r.getId().equals(revisionId)).findFirst().orElse(null);
    }

    /** 规范化 JSON：对象按键排序、数组保持顺序，保证相同输入得到相同指纹。 */
    private String canonicalJson(Object value) {
        return mapper.writeValueAsString(canonicalize(value));
    }

    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalize(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> ordered = new ArrayList<>(list.size());
            list.forEach(item -> ordered.add(canonicalize(item)));
            return ordered;
        }
        return value;
    }

    // ---------------- FR-14 多资料与授权 ----------------

    /**
     * 装载本次任务授权的全部资料：读取前按任务发起人重新校验权限（异步线程无请求上下文），
     * 解析失败/缺失的资料以 {@code parseError} 参与分析（只作待核实对象，不伪造正文）。
     */
    private RunInputs loadInputs(KnowledgeAnalysisRunEntity run) {
        String actor = run.getCreatedBy();
        List<String> ids = inputRevisionIds(run);
        List<KnowledgeMaterialRevisionEntity> loaded = new ArrayList<>();
        List<AnalysisStepInput.MaterialInput> materials = new ArrayList<>();
        for (String id : ids) {
            KnowledgeMaterialRevisionEntity revision = revisions.findById(id).orElse(null);
            if (revision == null) {
                materials.add(new AnalysisStepInput.MaterialInput(id, null, null, null,
                        "", List.of(), Map.of(), "资料修订不存在"));
                continue;
            }
            if (!authorization.canReadRevisionAs(id, actor)) {
                throw new NonRetryableTaskException("资料权限校验失败：任务发起人 " + actor
                        + " 无权读取修订 " + id + "，分析任务终止");
            }
            loaded.add(revision);
            materials.add(material(revision));
        }
        KnowledgeMaterialRevisionEntity primary = loaded.stream()
                .filter(r -> r.getId().equals(run.getRevisionId())).findFirst()
                .orElseThrow(() -> new NonRetryableTaskException(
                        "资料修订不存在: " + run.getRevisionId()));
        return new RunInputs(primary, loaded, ids, materials);
    }

    private AnalysisStepInput.MaterialInput material(KnowledgeMaterialRevisionEntity revision) {
        KnowledgeArtifactEntity artifact = artifactService.latestReadable(revision.getId()).orElse(null);
        if (artifact == null) {
            return new AnalysisStepInput.MaterialInput(revision.getId(), revision.getMaterialId(),
                    revision.getTitle(), revision.getFormat(), "", List.of(), staticFields(revision),
                    "缺少基础解析产物（正文/目录）");
        }
        List<Map<String, Object>> outline;
        try {
            outline = parseOutline(artifact.getOutlineJson());
        } catch (RuntimeException e) {
            return new AnalysisStepInput.MaterialInput(revision.getId(), revision.getMaterialId(),
                    revision.getTitle(), revision.getFormat(), artifact.getBody(), List.of(),
                    staticFields(revision), "基础解析目录损坏: " + e.getMessage());
        }
        return new AnalysisStepInput.MaterialInput(revision.getId(), revision.getMaterialId(),
                revision.getTitle(), revision.getFormat(), artifact.getBody(), outline,
                staticFields(revision), null);
    }

    /** 落库前再次校验授权：读取与落库之间权限可能被收回。 */
    private void verifyReadable(KnowledgeAnalysisRunEntity run, RunInputs inputs) {
        for (String id : inputs.revisionIds()) {
            if (!authorization.canReadRevisionAs(id, run.getCreatedBy())) {
                throw new IllegalStateException("资料权限已收回，分析产物不落库: " + id);
            }
        }
    }

    private void recordSuggestions(KnowledgeMaterialRevisionEntity revision, Map<String, Object> outputs) {
        Object classification = outputs == null ? null
                : outputs.get(AnalysisContracts.OUTPUT_CLASSIFICATION);
        if (classification == null) {
            return;
        }
        try {
            int written = classificationSuggestions.suggest(revision.getId(), classification);
            if (written > 0) {
                log.info("知识分析分类建议已落库: revisionId={} rows={}", revision.getId(), written);
            }
        } catch (RuntimeException e) {
            // 建议落库失败不影响已成功的分析产物（建议/静态值/确认值分列，可重跑补齐）
            log.warn("知识分析分类建议落库失败: revisionId={} err={}", revision.getId(), e.getMessage());
        }
    }

    private List<String> inputRevisionIds(KnowledgeAnalysisRunEntity run) {
        String json = run.getInputRevisionIdsJson();
        if (json != null && !json.isBlank()) {
            try {
                List<String> ids = mapper.readValue(json, new TypeReference<>() {
                });
                List<String> normalized = ids == null ? List.of() : ids.stream()
                        .filter(id -> id != null && !id.isBlank())
                        .map(String::trim).distinct().toList();
                if (!normalized.isEmpty()) {
                    return normalized;
                }
            } catch (RuntimeException e) {
                log.warn("分析任务授权的资料修订清单损坏，按单一主资料处理: runId={}", run.getId());
            }
        }
        return List.of(run.getRevisionId());
    }

    private Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("插件返回空结果，要求合法 JSON 对象");
        }
        Object value = mapper.readValue(json, Object.class);
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalStateException("插件结果必须是 JSON 对象");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        map.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private List<Map<String, Object>> parseOutline(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> out = mapper.readValue(json, new TypeReference<>() {
        });
        return out == null ? List.of() : out;
    }

    private Map<String, String> readMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            Map<String, String> raw = mapper.readValue(json, new TypeReference<>() {
            });
            return raw == null ? Map.of() : raw;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String clip(String message) {
        if (message == null) {
            return null;
        }
        return message.length() <= ERROR_CLIP ? message : message.substring(0, ERROR_CLIP);
    }

    /** 本次任务授权的资料上下文：主资料 + 全部已加载修订 + 插件可见的资料输入。 */
    private record RunInputs(KnowledgeMaterialRevisionEntity primary,
                             List<KnowledgeMaterialRevisionEntity> revisions,
                             List<String> revisionIds,
                             List<AnalysisStepInput.MaterialInput> materials) {
    }

    /** FR-18 步骤输入指纹：摘要值 + 分项输入 JSON（用于比对失效原因）。 */
    private record StepFingerprint(String value, String inputsJson) {
    }

    private record StepOutcome(boolean ok, String error, Map<String, Object> outputs) {

        static StepOutcome ok(Map<String, Object> outputs) {
            return new StepOutcome(true, null, outputs);
        }

        static StepOutcome fail(String error) {
            return new StepOutcome(false, error, Map.of());
        }
    }
}
