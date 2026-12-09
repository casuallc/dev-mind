package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.plugin.AnalysisContracts;
import com.devmind.knowledge.plugin.AnalysisStepInput;
import com.devmind.knowledge.plugin.AnalysisStepResult;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPlugin;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPluginRegistry;
import com.devmind.knowledge.plugin.KnowledgeAnalysisStepExecutor;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisStepRunRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskOptions;
import com.devmind.task.api.TaskSubmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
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
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * CAP-119 FR-12 分析任务编排：按步骤顺序执行，逐步持久化输入指纹、产物、状态、尝试次数与
 * 失败原因；必要步骤失败即暂停后续步骤（记 SKIPPED 与理由），非必要步骤失败跳过并记录；
 * 同任务重试复用指纹一致的成功步骤。调度复用 devmind-task（type=knowledge.analysis），
 * 不建第二套任务表。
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

    private final KnowledgeAnalysisRunRepository runs;
    private final KnowledgeAnalysisStepRunRepository stepRuns;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeArtifactService artifactService;
    private final KnowledgeAnalysisPluginRegistry registry;
    private final ObjectProvider<TaskSubmitter> taskSubmitter;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeClassificationSuggestionService classificationSuggestions;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisExecutionService(KnowledgeAnalysisRunRepository runs,
                                             KnowledgeAnalysisStepRunRepository stepRuns,
                                             KnowledgeMaterialRevisionRepository revisions,
                                             KnowledgeArtifactService artifactService,
                                             KnowledgeAnalysisPluginRegistry registry,
                                             ObjectProvider<TaskSubmitter> taskSubmitter,
                                             KnowledgeAuthorizationService authorization,
                                             KnowledgeClassificationSuggestionService classificationSuggestions,
                                             ObjectMapper mapper) {
        this.runs = runs;
        this.stepRuns = stepRuns;
        this.revisions = revisions;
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
                Map<String, Object> reused = reuseSucceeded(step);
                if (reused != null) {
                    outputs.putAll(reused);
                    continue;
                }
                // 产物丢失：按未完成步骤重跑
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
        String fingerprint = fingerprint(inputs, step);

        step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_RUNNING);
        step.setInputFingerprint(fingerprint);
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
                        revision, step.getId(), attempts, result.body(), fingerprint);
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
                stepRuns.save(step);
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

    /** 复用已完成步骤：指纹一致且产物存在时返回按输出类型重建的结果。 */
    private Map<String, Object> reuseSucceeded(KnowledgeAnalysisStepRunEntity step) {
        KnowledgeArtifactEntity artifact = step.getArtifactId() == null ? null
                : artifactService.stepArtifact(step.getId()).orElse(null);
        if (artifact == null) {
            return null;
        }
        Map<String, Object> parsed;
        try {
            parsed = parseObject(artifact.getBody());
        } catch (RuntimeException e) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        registry.find(step.getPluginId(), step.getPluginVersion()).ifPresentOrElse(plugin -> {
            for (String type : plugin.producedOutputs()) {
                out.put(type, parsed);
            }
        }, () -> out.put(AnalysisContracts.OUTPUT_ANALYSIS, parsed));
        log.info("知识分析步骤复用: runId={} step={} artifact={}",
                step.getRunId(), step.getStepKey(), artifact.getId());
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

    /** 输入指纹：全部授权资料内容摘要（按授权顺序）+ 插件版本 + 规范化配置；重试据此复用成功步骤。 */
    private String fingerprint(RunInputs inputs, KnowledgeAnalysisStepRunEntity step) {
        Map<String, String> config = new TreeMap<>(readMap(step.getConfigJson()));
        StringBuilder canonical = new StringBuilder();
        for (String id : inputs.revisionIds()) {
            if (canonical.length() > 0) {
                canonical.append('\n');
            }
            KnowledgeMaterialRevisionEntity revision = inputs.revisions().stream()
                    .filter(r -> r.getId().equals(id)).findFirst().orElse(null);
            canonical.append(id).append(':').append(revision == null ? "missing"
                    : revision.getContentDigest() == null ? revision.getId()
                    : revision.getContentDigest());
        }
        canonical.append('|').append(step.getPluginId()).append('@').append(step.getPluginVersion())
                .append('|').append(mapper.writeValueAsString(config));
        return sha256(canonical.toString());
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

    private record StepOutcome(boolean ok, String error, Map<String, Object> outputs) {

        static StepOutcome ok(Map<String, Object> outputs) {
            return new StepOutcome(true, null, outputs);
        }

        static StepOutcome fail(String error) {
            return new StepOutcome(false, error, Map.of());
        }
    }
}
