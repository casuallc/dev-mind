package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisBatchDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisBatchItemView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisBatchSummaryView;
import com.devmind.knowledge.model.KnowledgeAnalysisBatchEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisBatchItemEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeAnalysisBatchItemRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisBatchRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateVersionRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.service.KnowledgeAnalysisTemplateService.StepDefinition;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskOptions;
import com.devmind.task.api.TaskSubmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;

/**
 * CAP-119 FR-19 批量与多资料任务。
 *
 * <p>批量发起时把模板版本与资料/修订清单固化为批次与逐项记录；发起前的读取失败与分类不兼容
 * 直接记 SKIPPED 与原因（不阻断整批）。批次作为单个 devmind-task（type=knowledge.analysis.batch）
 * 执行，条目按可配置并发数（虚拟线程 + 信号量）逐项创建分析运行；部分失败记 PARTIAL，
 * 全部未成功记 FAILED，绝不包装成全量成功。失败/跳过条目可单独或整体重试。</p>
 */
@Service
public class KnowledgeAnalysisBatchService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAnalysisBatchService.class);

    public static final String TASK_TYPE = "knowledge.analysis.batch";
    private static final long MIN_TASK_TIMEOUT_MS = 60 * 1000L;
    private static final long MAX_TASK_TIMEOUT_MS = 2 * 60 * 60 * 1000L;
    private static final int ERROR_CLIP = 2000;
    private static final String UNREADABLE_REASON = "无权读取或资料不存在，已跳过";

    private final KnowledgeAnalysisBatchRepository batches;
    private final KnowledgeAnalysisBatchItemRepository items;
    private final KnowledgeAnalysisRunRepository runs;
    private final KnowledgeAnalysisTemplateVersionRepository versions;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeAnalysisRunService runService;
    private final KnowledgeAnalysisExecutionService executionService;
    private final KnowledgeAnalysisTemplateService templateService;
    private final KnowledgeAuthorizationService authorization;
    private final IdentityService identityService;
    private final KnowledgeAuditService audit;
    private final KnowledgeProperties props;
    private final ObjectProvider<TaskSubmitter> taskSubmitter;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisBatchService(KnowledgeAnalysisBatchRepository batches,
                                         KnowledgeAnalysisBatchItemRepository items,
                                         KnowledgeAnalysisRunRepository runs,
                                         KnowledgeAnalysisTemplateVersionRepository versions,
                                         KnowledgeMaterialRepository materials,
                                         KnowledgeMaterialRevisionRepository revisions,
                                         KnowledgeAnalysisRunService runService,
                                         KnowledgeAnalysisExecutionService executionService,
                                         KnowledgeAnalysisTemplateService templateService,
                                         KnowledgeAuthorizationService authorization,
                                         IdentityService identityService,
                                         KnowledgeAuditService audit,
                                         KnowledgeProperties props,
                                         ObjectProvider<TaskSubmitter> taskSubmitter,
                                         ObjectMapper mapper) {
        this.batches = batches;
        this.items = items;
        this.runs = runs;
        this.versions = versions;
        this.materials = materials;
        this.revisions = revisions;
        this.runService = runService;
        this.executionService = executionService;
        this.templateService = templateService;
        this.authorization = authorization;
        this.identityService = identityService;
        this.audit = audit;
        this.props = props;
        this.taskSubmitter = taskSubmitter;
        this.mapper = mapper;
    }

    // ---------------- 发起 / 查询 ----------------

    /**
     * 发起批量分析：revisionIds 与 materialIds 至少一项（materialIds 取各资料最新修订），
     * 重复目标去重。发起前逐项做读取与分类兼容性校验，失败项直接 SKIPPED 并记录原因；
     * 没有任何可执行条目时批次直接 FAILED，不派发执行。
     */
    @Transactional
    public AnalysisBatchDetailView create(String templateVersionId, List<String> revisionIds,
                                          List<String> materialIds, String name,
                                          Integer concurrency) {
        KnowledgeAnalysisTemplateVersionEntity version =
                runService.requirePublishedVersion(templateVersionId);
        List<String> revisionTargets = normalizeIds(revisionIds);
        List<String> materialTargets = normalizeIds(materialIds);
        if (revisionTargets.isEmpty() && materialTargets.isEmpty()) {
            throw bad("请选择至少一份资料或修订");
        }
        if (revisionTargets.size() + materialTargets.size() > props.getAnalysisBatchMaxItems()) {
            throw bad("批量分析一次最多 " + props.getAnalysisBatchMaxItems() + " 份资料");
        }
        int workers = concurrency == null
                ? props.getAnalysisBatchDefaultConcurrency() : concurrency;
        int maxWorkers = Math.max(1, props.getAnalysisBatchMaxConcurrency());
        if (workers < 1 || workers > maxWorkers) {
            throw bad("并发数需在 1~" + maxWorkers + " 之间");
        }
        String actor = identityService.currentActor();
        Instant now = Instant.now();
        KnowledgeAnalysisBatchEntity batch = new KnowledgeAnalysisBatchEntity();
        batch.setId(KnowledgeIds.of("kab"));
        batch.setName(trimToNull(name) == null
                ? "批量分析 " + version.getTemplateKey() + " v" + version.getVersion() : name.trim());
        batch.setTemplateId(version.getTemplateId());
        batch.setTemplateKey(version.getTemplateKey());
        batch.setTemplateVersion(version.getVersion());
        batch.setTemplateVersionId(version.getId());
        batch.setConcurrency(workers);
        batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_QUEUED);
        batch.setCreatedBy(actor);
        batch.setCreatedAt(now);
        batches.save(batch);

        Map<String, KnowledgeAnalysisBatchItemEntity> resolved = new LinkedHashMap<>();
        for (String revisionId : revisionTargets) {
            var item = resolveRevision(batch.getId(), revisionId, null, version.getId(), actor, now);
            resolved.putIfAbsent(itemKey(item), item);
        }
        for (String materialId : materialTargets) {
            var item = resolveMaterial(batch.getId(), materialId, version.getId(), actor, now);
            resolved.putIfAbsent(itemKey(item), item);
        }
        List<KnowledgeAnalysisBatchItemEntity> created = new ArrayList<>();
        int position = 0;
        for (KnowledgeAnalysisBatchItemEntity item : resolved.values()) {
            item.setPosition(position++);
            items.save(item);
            created.add(item);
        }
        long pending = created.stream()
                .filter(i -> KnowledgeAnalysisBatchItemEntity.STATUS_PENDING.equals(i.getStatus()))
                .count();
        if (pending == 0) {
            batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_FAILED);
            batch.setError(clip("全部条目在发起前即被跳过：共 " + created.size()
                    + " 条，均因无权读取、修订缺失或分类不兼容而未执行"));
            batch.setFinishedAt(Instant.now());
            batches.save(batch);
        } else {
            scheduleAfterCommit(batch.getId());
        }
        audit.record(actor, "analysis-batch", batch.getId(), "CREATE_ANALYSIS_BATCH", true,
                "template=" + version.getTemplateKey() + "@" + version.getVersion()
                        + " items=" + created.size() + " pending=" + pending);
        return detail(batch);
    }

    /** 创建人（或管理员）可见；他人批次一律 404，不泄露存在性。 */
    public List<AnalysisBatchSummaryView> list() {
        List<KnowledgeAnalysisBatchEntity> rows = authorization.isAdmin()
                ? batches.findTop100ByOrderByCreatedAtDesc()
                : batches.findTop100ByCreatedByOrderByCreatedAtDesc(identityService.currentActor());
        List<AnalysisBatchSummaryView> out = new ArrayList<>();
        for (KnowledgeAnalysisBatchEntity batch : rows) {
            out.add(summary(batch, items.findByBatchIdOrderByPositionAsc(batch.getId())));
        }
        return out;
    }

    public AnalysisBatchDetailView detail(String batchId) {
        return detail(requireVisible(batchId));
    }

    // ---------------- 重试 ----------------

    /**
     * 失败/跳过条目重试：itemIds 为空=全部可重试条目；指定时逐项校验归属与状态。
     * 复位条目后重新派发同一个批次任务，已成功条目不受影响。
     */
    @Transactional
    public AnalysisBatchDetailView retry(String batchId, List<String> itemIds) {
        KnowledgeAnalysisBatchEntity batch = requireVisible(batchId);
        if (KnowledgeAnalysisBatchEntity.STATUS_QUEUED.equals(batch.getStatus())
                || KnowledgeAnalysisBatchEntity.STATUS_RUNNING.equals(batch.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "批量分析正在排队或执行，不能重试: " + batchId);
        }
        List<KnowledgeAnalysisBatchItemEntity> rows =
                items.findByBatchIdOrderByPositionAsc(batchId);
        List<KnowledgeAnalysisBatchItemEntity> targets = new ArrayList<>();
        List<String> ids = normalizeIds(itemIds);
        if (!ids.isEmpty()) {
            for (String id : ids) {
                KnowledgeAnalysisBatchItemEntity item = rows.stream()
                        .filter(r -> r.getId().equals(id)).findFirst()
                        .orElseThrow(() -> bad("条目不属于该批量分析: " + id));
                if (!retryableStatus(item.getStatus())) {
                    throw new DevMindException(ErrorCode.CONFLICT,
                            "仅失败或跳过的条目可重试: " + id);
                }
                targets.add(item);
            }
        } else {
            for (KnowledgeAnalysisBatchItemEntity row : rows) {
                if (retryableStatus(row.getStatus())) {
                    targets.add(row);
                }
            }
        }
        if (targets.isEmpty()) {
            throw new DevMindException(ErrorCode.CONFLICT, "没有可重试的条目: " + batchId);
        }
        for (KnowledgeAnalysisBatchItemEntity item : targets) {
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_PENDING);
            item.setReason(null);
            item.setRunId(null);
            item.setStartedAt(null);
            item.setFinishedAt(null);
            items.save(item);
        }
        batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_QUEUED);
        batch.setError(null);
        batch.setStartedAt(null);
        batch.setFinishedAt(null);
        batches.save(batch);
        scheduleAfterCommit(batchId);
        audit.record(identityService.currentActor(), "analysis-batch", batchId,
                "RETRY_ANALYSIS_BATCH", true, "items=" + targets.size());
        return detail(batch);
    }

    // ---------------- 执行 ----------------

    /**
     * 事务提交后异步派发；无事务上下文（单测）立即派发。与单任务执行器同一姿势：
     * afterCommit 换线程用独立事务提交，避免沿用已提交事务绑定的 EntityManager。
     */
    public void scheduleAfterCommit(String batchId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    Thread.startVirtualThread(() -> dispatch(batchId));
                }
            });
        } else {
            dispatch(batchId);
        }
    }

    private void dispatch(String batchId) {
        TaskSubmitter submitter = taskSubmitter.getIfAvailable();
        if (submitter == null) {
            log.warn("未装配 TaskSubmitter，批量分析只登记不派发: batchId={}", batchId);
            return;
        }
        try {
            submitter.submit(TASK_TYPE, mapper.writeValueAsString(Map.of("batchId", batchId)),
                    TaskOptions.builder()
                            .name("知识批量分析 " + batchId)
                            .retryMaxAttempts(1)
                            .timeoutMs(taskTimeout(batchId))
                            .build());
        } catch (RuntimeException e) {
            log.error("批量分析派发失败: batchId={} err={}", batchId, e.getMessage());
            batches.findById(batchId).ifPresent(batch -> {
                batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_FAILED);
                batch.setError(clip("批量分析派发失败: " + e.getMessage()));
                batch.setFinishedAt(Instant.now());
                batches.save(batch);
            });
        }
    }

    /** 超时按单条目步骤（超时×尝试）之和 × 并发波次估算，夹在 1 分钟~2 小时。 */
    private long taskTimeout(String batchId) {
        KnowledgeAnalysisBatchEntity batch = batches.findById(batchId).orElse(null);
        if (batch == null) {
            return MIN_TASK_TIMEOUT_MS;
        }
        long perItem = 0;
        KnowledgeAnalysisTemplateVersionEntity version =
                versions.findById(batch.getTemplateVersionId()).orElse(null);
        if (version != null) {
            try {
                for (StepDefinition step : templateService.stepsOf(version)) {
                    perItem += Math.max(1, step.timeoutSeconds()) * 1000L
                            * Math.max(1, step.maxAttempts());
                }
            } catch (RuntimeException e) {
                log.warn("批量分析步骤快照读取失败，按最小超时估算: batchId={} err={}",
                        batchId, e.getMessage());
            }
        }
        if (perItem <= 0) {
            perItem = 60_000L;
        }
        int total = (int) items.countByBatchId(batchId);
        int workers = Math.max(1, Math.min(batch.getConcurrency(),
                props.getAnalysisBatchMaxConcurrency()));
        long waves = Math.max(1, (total + workers - 1) / workers);
        return Math.min(MAX_TASK_TIMEOUT_MS,
                Math.max(MIN_TASK_TIMEOUT_MS, perItem * waves + 60_000L));
    }

    /**
     * 执行批次：只处理 PENDING 条目（重试/断点续跑幂等）；按固定并发数在虚拟线程上逐项
     * 创建并执行分析运行。某条目失败不影响其他条目；结束后按计数落批次终态。
     */
    public void executeBatch(String batchId, TaskContext ctx) {
        KnowledgeAnalysisBatchEntity batch = batches.findById(batchId)
                .orElseThrow(() -> new NonRetryableTaskException("批量分析任务不存在: " + batchId));
        if (terminal(batch.getStatus())) {
            return;
        }
        batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_RUNNING);
        if (batch.getStartedAt() == null) {
            batch.setStartedAt(Instant.now());
        }
        batch.setError(null);
        batch.setFinishedAt(null);
        batches.save(batch);

        List<KnowledgeAnalysisBatchItemEntity> rows =
                items.findByBatchIdOrderByPositionAsc(batchId);
        List<KnowledgeAnalysisBatchItemEntity> pending = rows.stream()
                .filter(i -> KnowledgeAnalysisBatchItemEntity.STATUS_PENDING.equals(i.getStatus()))
                .toList();
        int workers = Math.max(1, Math.min(batch.getConcurrency(),
                props.getAnalysisBatchMaxConcurrency()));
        Semaphore permits = new Semaphore(workers);
        List<Thread> threads = new ArrayList<>();
        for (KnowledgeAnalysisBatchItemEntity item : pending) {
            if (cancelled(ctx)) {
                break;
            }
            try {
                permits.acquire();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            Thread worker = Thread.startVirtualThread(() -> {
                try {
                    executeItem(batch, item, ctx);
                } finally {
                    permits.release();
                }
            });
            threads.add(worker);
        }
        for (Thread worker : threads) {
            try {
                worker.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (cancelled(ctx)) {
            for (KnowledgeAnalysisBatchItemEntity item : items.findByBatchIdOrderByPositionAsc(batchId)) {
                if (KnowledgeAnalysisBatchItemEntity.STATUS_PENDING.equals(item.getStatus())) {
                    item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
                    item.setReason("任务取消或超时，未执行");
                    item.setFinishedAt(Instant.now());
                    items.save(item);
                }
            }
        }
        finish(batch);
    }

    private void executeItem(KnowledgeAnalysisBatchEntity batch,
                             KnowledgeAnalysisBatchItemEntity item, TaskContext ctx) {
        item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_RUNNING);
        item.setStartedAt(Instant.now());
        item.setFinishedAt(null);
        item.setReason(null);
        item.setAttempts(item.getAttempts() + 1);
        items.save(item);
        if (item.getRevisionId() == null) {
            skip(item, "资料暂无可用修订，已跳过");
            return;
        }
        try {
            KnowledgeAnalysisRunEntity run = runService.createRunForBatch(
                    item.getRevisionId(), batch.getTemplateVersionId(), batch.getCreatedBy());
            item.setRunId(run.getId());
            items.save(item);
            try {
                executionService.executeRun(run.getId(), ctx);
            } catch (NonRetryableTaskException e) {
                // 运行与步骤的失败原因已落库，下面按最终状态归类
                log.info("批量分析条目运行失败: batchId={} itemId={} err={}",
                        batch.getId(), item.getId(), e.getMessage());
            }
            KnowledgeAnalysisRunEntity finished = runs.findById(run.getId()).orElse(run);
            if (KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED.equals(finished.getStatus())) {
                item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED);
                item.setReason(null);
            } else {
                item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
                item.setReason(clip(finished.getError() == null
                        ? "分析任务未成功: " + finished.getStatus() : finished.getError()));
            }
        } catch (DevMindException e) {
            // 发起后权限被收回、模板停用或分类变化：条目跳过并记录原因
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason(clip(e.getMessage()));
        } catch (RuntimeException e) {
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
            item.setReason(clip("执行异常: " + e.getMessage()));
        } finally {
            item.setFinishedAt(Instant.now());
            items.save(item);
        }
    }

    /** 按最终计数落批次状态：全成功→SUCCEEDED；全未成功→FAILED；其余→PARTIAL。 */
    private void finish(KnowledgeAnalysisBatchEntity batch) {
        List<KnowledgeAnalysisBatchItemEntity> rows =
                items.findByBatchIdOrderByPositionAsc(batch.getId());
        int total = rows.size();
        int succeeded = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED);
        int failed = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
        int skipped = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
        if (succeeded == total) {
            batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_SUCCEEDED);
            batch.setError(null);
        } else {
            String summary = "成功 " + succeeded + "/" + total
                    + "（失败 " + failed + "，跳过 " + skipped + "）";
            if (succeeded == 0) {
                batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_FAILED);
                batch.setError(clip("批量分析失败：" + summary));
            } else {
                batch.setStatus(KnowledgeAnalysisBatchEntity.STATUS_PARTIAL);
                batch.setError(clip("部分失败：" + summary));
            }
        }
        batch.setFinishedAt(Instant.now());
        batches.save(batch);
        log.info("知识批量分析结束: batchId={} status={} succeeded={} failed={} skipped={}",
                batch.getId(), batch.getStatus(), succeeded, failed, skipped);
    }

    // ---------------- 发起前逐项校验 ----------------

    private KnowledgeAnalysisBatchItemEntity resolveMaterial(String batchId, String materialId,
                                                             String templateVersionId,
                                                             String actor, Instant now) {
        KnowledgeMaterialEntity material = materials.findById(materialId).orElse(null);
        if (material == null || !authorization.canReadMaterialAs(material, actor)) {
            KnowledgeAnalysisBatchItemEntity item = newItem(batchId, now);
            item.setMaterialId(materialId);
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason(UNREADABLE_REASON);
            item.setFinishedAt(now);
            return item;
        }
        KnowledgeMaterialRevisionEntity revision =
                revisions.findFirstByMaterialIdOrderByRevisionNoDesc(materialId).orElse(null);
        if (revision == null) {
            KnowledgeAnalysisBatchItemEntity item = newItem(batchId, now);
            item.setMaterialId(materialId);
            item.setTitle(material.getSourceRecordId());
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason("资料暂无可用修订，已跳过");
            item.setFinishedAt(now);
            return item;
        }
        return resolveRevision(batchId, revision.getId(), material, templateVersionId, actor, now);
    }

    private KnowledgeAnalysisBatchItemEntity resolveRevision(String batchId, String revisionId,
                                                              KnowledgeMaterialEntity knownMaterial,
                                                              String templateVersionId,
                                                              String actor, Instant now) {
        KnowledgeAnalysisBatchItemEntity item = newItem(batchId, now);
        item.setRevisionId(revisionId);
        KnowledgeMaterialRevisionEntity revision = revisions.findById(revisionId).orElse(null);
        if (revision == null) {
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason(UNREADABLE_REASON);
            item.setFinishedAt(now);
            return item;
        }
        KnowledgeMaterialEntity material = knownMaterial != null ? knownMaterial
                : materials.findById(revision.getMaterialId()).orElse(null);
        if (material == null || !authorization.canReadMaterialAs(material, actor)) {
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason(UNREADABLE_REASON);
            item.setFinishedAt(now);
            return item;
        }
        item.setMaterialId(material.getId());
        item.setTitle(revision.getTitle() == null ? material.getSourceRecordId() : revision.getTitle());
        try {
            runService.resolveForRevision(revisionId, templateVersionId,
                    KnowledgeAnalysisRunEntity.SOURCE_BATCH);
        } catch (DevMindException e) {
            item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
            item.setReason(clip(e.getErrorCode() == ErrorCode.NOT_FOUND
                    ? UNREADABLE_REASON : e.getMessage()));
            item.setFinishedAt(now);
        }
        return item;
    }

    private KnowledgeAnalysisBatchItemEntity newItem(String batchId, Instant now) {
        KnowledgeAnalysisBatchItemEntity item = new KnowledgeAnalysisBatchItemEntity();
        item.setId(KnowledgeIds.of("kbi"));
        item.setBatchId(batchId);
        item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_PENDING);
        item.setCreatedAt(now);
        return item;
    }

    private static String itemKey(KnowledgeAnalysisBatchItemEntity item) {
        return item.getRevisionId() != null ? item.getRevisionId() : "M:" + item.getMaterialId();
    }

    // ---------------- 视图 ----------------

    private AnalysisBatchDetailView detail(KnowledgeAnalysisBatchEntity batch) {
        List<KnowledgeAnalysisBatchItemEntity> rows =
                items.findByBatchIdOrderByPositionAsc(batch.getId());
        Map<String, String> runStatuses = new HashMap<>();
        List<String> runIds = rows.stream().map(KnowledgeAnalysisBatchItemEntity::getRunId)
                .filter(id -> id != null).distinct().toList();
        if (!runIds.isEmpty()) {
            for (KnowledgeAnalysisRunEntity run : runs.findAllById(runIds)) {
                runStatuses.put(run.getId(), run.getStatus());
            }
        }
        List<AnalysisBatchItemView> itemViews = rows.stream()
                .map(row -> new AnalysisBatchItemView(row.getId(), row.getPosition(),
                        row.getRevisionId(), row.getMaterialId(), row.getTitle(), row.getStatus(),
                        row.getReason(), row.getRunId(),
                        row.getRunId() == null ? null : runStatuses.get(row.getRunId()),
                        row.getAttempts(), row.getStartedAt(), row.getFinishedAt()))
                .toList();
        return new AnalysisBatchDetailView(summary(batch, rows), itemViews);
    }

    private AnalysisBatchSummaryView summary(KnowledgeAnalysisBatchEntity batch,
                                             List<KnowledgeAnalysisBatchItemEntity> rows) {
        int total = rows.size();
        int pending = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_PENDING);
        int running = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_RUNNING);
        int succeeded = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED);
        int failed = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
        int skipped = count(rows, KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
        boolean retryable = terminal(batch.getStatus()) && failed + skipped > 0;
        return new AnalysisBatchSummaryView(batch.getId(), batch.getName(), batch.getTemplateId(),
                batch.getTemplateKey(), batch.getTemplateVersion(), batch.getTemplateVersionId(),
                batch.getStatus(), batch.getConcurrency(), total, pending, running, succeeded,
                failed, skipped, retryable, batch.getCreatedBy(), batch.getCreatedAt(),
                batch.getStartedAt(), batch.getFinishedAt(), batch.getError());
    }

    private KnowledgeAnalysisBatchEntity requireVisible(String batchId) {
        KnowledgeAnalysisBatchEntity batch = batches.findById(batchId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "批量分析任务不存在或无权访问"));
        if (!authorization.isAdmin()
                && !identityService.currentActor().equals(batch.getCreatedBy())) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "批量分析任务不存在或无权访问");
        }
        return batch;
    }

    private void skip(KnowledgeAnalysisBatchItemEntity item, String reason) {
        item.setStatus(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
        item.setReason(reason);
        item.setFinishedAt(Instant.now());
        items.save(item);
    }

    // ---------------- 工具 ----------------

    private static int count(List<KnowledgeAnalysisBatchItemEntity> rows, String status) {
        int n = 0;
        for (KnowledgeAnalysisBatchItemEntity row : rows) {
            if (status.equals(row.getStatus())) {
                n++;
            }
        }
        return n;
    }

    private static boolean retryableStatus(String status) {
        return KnowledgeAnalysisBatchItemEntity.STATUS_FAILED.equals(status)
                || KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED.equals(status);
    }

    private static boolean terminal(String status) {
        return KnowledgeAnalysisBatchEntity.STATUS_SUCCEEDED.equals(status)
                || KnowledgeAnalysisBatchEntity.STATUS_PARTIAL.equals(status)
                || KnowledgeAnalysisBatchEntity.STATUS_FAILED.equals(status);
    }

    private static boolean cancelled(TaskContext ctx) {
        return ctx != null && ctx.isCancelled();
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

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String clip(String message) {
        if (message == null) {
            return null;
        }
        String text = message.trim();
        return text.length() <= ERROR_CLIP ? text : text.substring(0, ERROR_CLIP) + "…";
    }

    private static DevMindException bad(String message) {
        return new DevMindException(ErrorCode.BAD_REQUEST, message);
    }
}
