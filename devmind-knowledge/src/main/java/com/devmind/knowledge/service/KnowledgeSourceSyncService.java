package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceRunItemView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceRunView;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.model.KnowledgeSourceRunEntity;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import com.devmind.knowledge.repo.KnowledgeSourceRunRepository;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskOptions;
import com.devmind.task.api.TaskSubmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * CAP-119 FR-07/FR-08 来源同步运行：手动/周期触发与失败重试，逐项经统一接收网关登记，
 * 游标仅推进到最后一个连续确认条目（FR-08「连续确认」语义）。
 *
 * <p>运行台账是本服务的 {@code knowledge_source_run}；调度、租约与执行线程复用
 * devmind-task（type=knowledge.sync），不建第二套任务表。同一实例同一时间只允许一个
 * RUNNING 运行（触发校验 + 条带锁兜底）。</p>
 */
@Service
public class KnowledgeSourceSyncService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSourceSyncService.class);
    private static final DateTimeFormatter GLOBAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    public static final String TASK_TYPE = "knowledge.sync";
    /** 单次运行最长执行时长（超时由任务框架中断，运行落 FAILED）。 */
    private static final long RUN_TIMEOUT_MS = 30 * 60 * 1000L;

    private final KnowledgeSourceInstanceRepository sources;
    private final KnowledgeSourceRunRepository runs;
    private final KnowledgeSourceService sourceService;
    private final KnowledgeIngestService ingest;
    private final KnowledgeProperties props;
    private final ObjectProvider<TaskSubmitter> taskSubmitter;
    private final ObjectMapper mapper;
    private final TransactionOperations transactions;

    private final Object[] locks = new Object[64];

    public KnowledgeSourceSyncService(KnowledgeSourceInstanceRepository sources,
                                      KnowledgeSourceRunRepository runs,
                                      KnowledgeSourceService sourceService,
                                      KnowledgeIngestService ingest,
                                      KnowledgeProperties props,
                                      ObjectProvider<TaskSubmitter> taskSubmitter,
                                      ObjectMapper mapper,
                                      TransactionOperations transactions) {
        this.sources = sources;
        this.runs = runs;
        this.sourceService = sourceService;
        this.ingest = ingest;
        this.props = props;
        this.taskSubmitter = taskSubmitter;
        this.mapper = mapper;
        this.transactions = transactions;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    // ---------------- 触发 / 重试 ----------------

    /** 手动触发：登记运行并提交 devmind-task 异步执行。 */
    public SourceRunView triggerRun(String sourceId, String actor) {
        String runId = createRun(sourceId, KnowledgeSourceInstanceEntity.TRIGGER_MANUAL, null, actor);
        submitTask(runId, sourceId);
        return getRun(sourceId, runId);
    }

    /** 失败重试：从来源当前的连续确认位置继续，尊重后续手工调整。 */
    public SourceRunView retryRun(String sourceId, String runId, String actor) {
        KnowledgeSourceRunEntity original = requireRun(sourceId, runId);
        if (KnowledgeSourceRunEntity.STATUS_RUNNING.equals(original.getStatus())
                || KnowledgeSourceRunEntity.STATUS_SUCCESS.equals(original.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "仅 PARTIAL/FAILED 的运行可重试（当前 " + original.getStatus() + "）");
        }
        String newRunId = createRun(sourceId, KnowledgeSourceInstanceEntity.TRIGGER_RETRY, runId, actor);
        submitTask(newRunId, sourceId);
        return getRun(sourceId, newRunId);
    }

    /** 周期任务入口（payload 只带 sourceInstanceId）：登记并内联执行。 */
    public void runScheduled(String sourceId, TaskContext ctx) {
        String runId = createRun(sourceId, KnowledgeSourceInstanceEntity.TRIGGER_SCHEDULED, null, "system");
        executeRun(runId, ctx);
    }

    /**
     * 登记运行（触发校验 + 快照）。同一实例存在 RUNNING 运行即 409；
     * 条带锁兜底触发与执行线程的并发。
     */
    private String createRun(String sourceId, String triggerMode, String retryOfRunId, String actor) {
        synchronized (lock("run:" + sourceId)) {
            KnowledgeSourceInstanceEntity instance = sourceService.requireInstance(sourceId);
            if (!KnowledgeSourceInstanceEntity.STATUS_ACTIVE.equals(instance.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "来源实例已停用: " + sourceId);
            }
            KnowledgeCollectionPlugin plugin = sourceService.requirePlugin(instance);
            if (!plugin.supportsCollect()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "插件 " + plugin.pluginId() + " 不支持拉取采集，不能发起同步运行");
            }
            if (runs.existsBySourceInstanceIdAndStatus(sourceId, KnowledgeSourceRunEntity.STATUS_RUNNING)) {
                throw new DevMindException(ErrorCode.CONFLICT, "来源实例已有进行中的同步运行: " + sourceId);
            }
            String cursorBefore = retryOfRunId == null && plugin.rescanOnNewRun()
                    ? null : instance.getSyncCursor();
            KnowledgeSourceRunEntity run = new KnowledgeSourceRunEntity();
            run.setId(KnowledgeIds.of("run"));
            run.setSourceInstanceId(sourceId);
            run.setTriggerMode(triggerMode);
            run.setConfigSnapshotJson(sourceService.get(sourceId).configJson());
            run.setCursorBefore(cursorBefore);
            run.setCursorAfter(cursorBefore);
            run.setStatus(KnowledgeSourceRunEntity.STATUS_RUNNING);
            run.setRetryOfRunId(retryOfRunId);
            run.setCreatedBy(actor);
            run.setStartedAt(Instant.now());
            run.setSourceUpdatedAt(instance.getUpdatedAt());
            run.setItemsJson("[]");
            runs.save(run);
            return run.getId();
        }
    }

    private void submitTask(String runId, String sourceId) {
        synchronized (lock("run:" + sourceId)) {
            String taskId;
            try {
                TaskSubmitter submitter = taskSubmitter.getIfAvailable();
                if (submitter == null) {
                    throw new IllegalStateException("devmind-task 未装配");
                }
                String payload = mapper.writeValueAsString(Map.of("runId", runId));
                taskId = submitter.submit(TASK_TYPE, payload, TaskOptions.builder()
                        .name("知识来源同步 " + sourceId)
                        .retryMaxAttempts(1)
                        .timeoutMs(RUN_TIMEOUT_MS)
                        .build());
            } catch (RuntimeException e) {
                failRun(runId, "无法提交同步任务: " + e.getMessage());
                throw new DevMindException(ErrorCode.INTERNAL, "无法提交同步任务", e);
            }
            runs.setTaskId(runId, taskId);
        }
    }

    // ---------------- 执行（devmind-task handler 调用） ----------------

    /**
     * 执行同步运行：拉取→逐项登记→游标连续推进。幂等——终态运行直接返回；
     * 任务框架重试时重放本方法，已登记条目经幂等键命中 REPLAY，不产生重复修订。
     */
    public void executeRun(String runId, TaskContext ctx) {
        KnowledgeSourceRunEntity queued = runs.findById(runId)
                .orElseThrow(() -> new NonRetryableTaskException("同步运行不存在: " + runId));
        KnowledgeSourceRunEntity run;
        synchronized (lock("run:" + queued.getSourceInstanceId())) {
            run = requireRun(queued.getSourceInstanceId(), runId);
        }
        if (!KnowledgeSourceRunEntity.STATUS_RUNNING.equals(run.getStatus())) {
            return;
        }
        KnowledgeSourceInstanceEntity instance = sources.findById(run.getSourceInstanceId())
                .orElse(null);
        if (instance == null) {
            failAndThrow(run, "来源实例已删除: " + run.getSourceInstanceId());
            return;
        }
        Instant expectedUpdatedAt = instance.getUpdatedAt();
        String expectedCursor = instance.getSyncCursor();
        int configVersion = instance.getConfigVersion();
        Instant sourceUpdatedAt = run.getSourceUpdatedAt();
        boolean sourceChanged = sourceUpdatedAt == null
                ? expectedUpdatedAt != null && expectedUpdatedAt.isAfter(run.getStartedAt())
                : !sourceUpdatedAt.equals(expectedUpdatedAt);
        if (sourceChanged || !KnowledgeSourceInstanceEntity.STATUS_ACTIVE.equals(instance.getStatus())) {
            failAndThrow(run, "来源已停用或在排队期间发生变更，请重新触发");
        }
        KnowledgeCollectionPlugin plugin;
        Map<String, String> config;
        try {
            plugin = sourceService.requirePlugin(instance);
            config = sourceService.decryptedConfig(instance);
        } catch (RuntimeException e) {
            failAndThrow(run, e.getMessage());
            return;
        }
        MappingSnapshot mapping = parseMapping(instance.getMappingJson());
        String syncActor = instance.getMaintainer() == null || instance.getMaintainer().isBlank()
                ? "system" : instance.getMaintainer();

        List<SourceRunItemView> items = new ArrayList<>();
        int received = 0;
        int replay = 0;
        int failed = 0;
        boolean gap = false;
        String fetchCursor = run.getCursorBefore();
        String confirmedCursor = run.getCursorBefore();
        String fatal = null;
        try {
            boolean hasMore;
            do {
                if (cancelled(ctx)) {
                    throw new SyncCancelled();
                }
                CollectionContracts.CollectResult batch =
                        plugin.collect(config, fetchCursor, props.getCollectBatchSize());
                List<CollectionContracts.CollectItem> batchItems =
                        batch.items() == null ? List.of() : batch.items();
                for (CollectionContracts.CollectItem item : batchItems) {
                    if (cancelled(ctx)) {
                        throw new SyncCancelled();
                    }
                    if (item.preFailure() != null && !item.preFailure().isBlank()) {
                        failed++;
                        gap = true;
                        items.add(new SourceRunItemView(item.sourceRecordId(), item.title(),
                                KnowledgeSourceRunEntity.ITEM_FAILED, null, null,
                                clip(item.preFailure(), 480)));
                        log.warn("知识同步条目采集侧失败: runId={} record={} err={}",
                                runId, item.sourceRecordId(), item.preFailure());
                    } else {
                        try {
                            ReceiptView receipt = ingest.submitAs(toCommand(runId, instance, mapping, item), syncActor);
                            items.add(new SourceRunItemView(item.sourceRecordId(), item.title(),
                                    receipt.replay()
                                            ? KnowledgeSourceRunEntity.ITEM_REPLAY
                                            : KnowledgeSourceRunEntity.ITEM_RECEIVED,
                                    receipt.submissionId(), receipt.revisionId(), null));
                            if (receipt.replay()) {
                                replay++;
                            } else {
                                received++;
                            }
                        } catch (RuntimeException e) {
                            failed++;
                            gap = true;
                            items.add(new SourceRunItemView(item.sourceRecordId(), item.title(),
                                    KnowledgeSourceRunEntity.ITEM_FAILED, null, null, e.getMessage()));
                            log.warn("知识同步条目接收失败: runId={} record={} err={}",
                                    runId, item.sourceRecordId(), e.getMessage());
                        }
                    }
                    if (!gap && item.cursorAfter() != null) {
                        confirmedCursor = item.cursorAfter();
                    }
                    if (item.cursorAfter() != null) {
                        fetchCursor = item.cursorAfter();
                    }
                }
                hasMore = batch.hasMore();
            } while (hasMore);
        } catch (SyncCancelled e) {
            fatal = "同步运行被取消或超时中断";
        } catch (RuntimeException e) {
            fatal = "来源拉取失败: " + e.getMessage();
            log.warn("知识同步拉取失败: runId={} err={}", runId, e.getMessage());
        }

        int total = received + replay + failed;
        run.setTotalCount(total);
        run.setReceivedCount(received);
        run.setReplayCount(replay);
        run.setFailedCount(failed);
        run.setCursorAfter(confirmedCursor);
        run.setItemsJson(writeItems(items));
        run.setFinishedAt(Instant.now());
        if (fatal != null) {
            run.setStatus(KnowledgeSourceRunEntity.STATUS_FAILED);
            run.setError(clip(fatal, 950));
        } else if (failed > 0) {
            run.setStatus(KnowledgeSourceRunEntity.STATUS_PARTIAL);
            run.setError(failed + " 个条目接收失败，可修正后重试（游标停在连续确认位置）");
        } else {
            run.setStatus(KnowledgeSourceRunEntity.STATUS_SUCCESS);
        }
        persistRunAndCursor(run, configVersion, expectedCursor, expectedUpdatedAt);
        log.info("知识同步运行结束: runId={} status={} total={} received={} replay={} failed={} cursor {} -> {}",
                runId, run.getStatus(), total, received, replay, failed,
                run.getCursorBefore(), run.getCursorAfter());
        if (fatal != null) {
            throw new NonRetryableTaskException(fatal);
        }
    }

    /** 仅在来源仍与执行起点一致时写回游标。 */
    private void persistRunAndCursor(KnowledgeSourceRunEntity run, int configVersion,
                                     String expectedCursor, Instant expectedUpdatedAt) {
        String sourceId = run.getSourceInstanceId();
        synchronized (lock("run:" + sourceId)) {
            transactions.executeWithoutResult(status -> {
                if (!Objects.equals(expectedCursor, run.getCursorAfter())
                        && sources.advanceCursor(sourceId, configVersion, expectedCursor, expectedUpdatedAt,
                                run.getCursorAfter(), Instant.now()) == 0) {
                    log.info("来源已变更，保留当前游标: runId={} sourceId={}", run.getId(), sourceId);
                }
                runs.save(run);
            });
        }
    }

    private void failRun(String runId, String error) {
        runs.findById(runId).ifPresent(run -> {
            run.setStatus(KnowledgeSourceRunEntity.STATUS_FAILED);
            run.setError(clip(error, 950));
            run.setFinishedAt(Instant.now());
            runs.save(run);
        });
    }

    private void failAndThrow(KnowledgeSourceRunEntity run, String error) {
        run.setStatus(KnowledgeSourceRunEntity.STATUS_FAILED);
        run.setError(clip(error, 950));
        run.setFinishedAt(Instant.now());
        runs.save(run);
        throw new NonRetryableTaskException(error);
    }

    // ---------------- 查询 ----------------

    public List<SourceRunView> listRuns(String sourceId) {
        sourceService.requireInstance(sourceId);
        return runs.findBySourceInstanceIdOrderByStartedAtDesc(sourceId).stream()
                .limit(100).map(this::toView).toList();
    }

    public SourceRunView getRun(String sourceId, String runId) {
        return toView(requireRun(sourceId, runId));
    }

    private KnowledgeSourceRunEntity requireRun(String sourceId, String runId) {
        KnowledgeSourceRunEntity run = runs.findById(runId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "同步运行不存在: " + runId));
        if (!run.getSourceInstanceId().equals(sourceId)) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "同步运行不存在: " + runId);
        }
        return run;
    }

    private SourceRunView toView(KnowledgeSourceRunEntity run) {
        return new SourceRunView(run.getId(), run.getSourceInstanceId(), run.getTriggerMode(),
                run.getStatus(), run.getCursorBefore(), run.getCursorAfter(),
                run.getTotalCount(), run.getReceivedCount(), run.getReplayCount(), run.getFailedCount(),
                run.getError(), run.getTaskId(), run.getCreatedBy(),
                run.getStartedAt(), run.getFinishedAt(), readItems(run.getItemsJson()));
    }

    // ---------------- 条目 → 接收命令 ----------------

    private IngestCommand toCommand(String runId, KnowledgeSourceInstanceEntity instance,
                                    MappingSnapshot mapping, CollectionContracts.CollectItem item) {
        String recordId = item.sourceRecordId();
        if (recordId == null || recordId.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "采集条目缺少 sourceRecordId");
        }
        // 标识运行中的一次采集，重复执行同一运行时可重放；跨运行由网关判定资料修订。
        String occurrence = String.join("\u0000", runId, recordId.trim(),
                Objects.toString(item.cursorAfter(), ""), Objects.toString(item.sourceRevision(), ""),
                contentDigest(item));
        String submissionKey = "sync:" + KnowledgeIngestService.sha256(occurrence.getBytes(StandardCharsets.UTF_8));
        List<String> domains = item.businessDomains() == null || item.businessDomains().isEmpty()
                ? mapping.businessDomains() : item.businessDomains();
        List<String> types = item.contentTypes() == null || item.contentTypes().isEmpty()
                ? mapping.contentTypes() : item.contentTypes();
        String valueSource = item.businessDomains() == null || item.businessDomains().isEmpty()
                ? mapping.valueSource() : KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED;
        return new IngestCommand("1", instance.getPluginId(), instance.getId(), submissionKey,
                recordId.trim(),
                item.sourceRevision() == null || item.sourceRevision().isBlank()
                        ? null : item.sourceRevision().trim(),
                item.title(), item.format(), item.textContent(),
                item.fileBytes(), item.fileName(), item.fileContentType(),
                item.sourceUrl(), item.sourceLocation(),
                item.sourceUpdatedAt() == null ? null
                        : GLOBAL_TIME.format(item.sourceUpdatedAt().atZone(ZoneId.systemDefault())),
                null, domains, types, valueSource, item.tags(),
                instance.getDefaultAccessMode(), instance.getDefaultSensitivity(),
                instance.getProjectId(), item.sourceFields(), instance.getMaintainer(), null);
    }

    private static String contentDigest(CollectionContracts.CollectItem item) {
        byte[] basis = item.fileBytes() != null
                ? item.fileBytes()
                : (item.textContent() == null ? "" : item.textContent())
                        .getBytes(StandardCharsets.UTF_8);
        return KnowledgeIngestService.sha256(basis);
    }

    // ---------------- 小工具 ----------------

    private record MappingSnapshot(List<String> businessDomains, List<String> contentTypes,
                                   String valueSource) {
        static MappingSnapshot empty() {
            return new MappingSnapshot(List.of(), List.of(), KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED);
        }
    }

    private MappingSnapshot parseMapping(String mappingJson) {
        if (mappingJson == null || mappingJson.isBlank()) {
            return MappingSnapshot.empty();
        }
        try {
            Map<String, Object> map = mapper.readValue(mappingJson, new TypeReference<>() {
            });
            return new MappingSnapshot(stringList(map.get("businessDomains")),
                    stringList(map.get("contentTypes")),
                    map.get("valueSource") instanceof String v ? v : KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED);
        } catch (RuntimeException e) {
            log.warn("来源分类映射解析失败，按空映射处理: {}", e.getMessage());
            return MappingSnapshot.empty();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        if (value instanceof List<?> list) {
            return ((List<Object>) list).stream().filter(Objects::nonNull)
                    .map(Object::toString).toList();
        }
        return List.of();
    }

    private String writeItems(List<SourceRunItemView> items) {
        List<Map<String, Object>> raw = new ArrayList<>();
        for (SourceRunItemView item : items) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("sourceRecordId", item.sourceRecordId());
            entry.put("title", item.title());
            entry.put("status", item.status());
            entry.put("submissionId", item.submissionId());
            entry.put("revisionId", item.revisionId());
            entry.put("error", item.error());
            raw.add(entry);
        }
        return mapper.writeValueAsString(raw);
    }

    private List<SourceRunItemView> readItems(String itemsJson) {
        if (itemsJson == null || itemsJson.isBlank()) {
            return List.of();
        }
        try {
            List<Map<String, Object>> raw = mapper.readValue(itemsJson, new TypeReference<>() {
            });
            List<SourceRunItemView> items = new ArrayList<>();
            for (Map<String, Object> entry : raw) {
                items.add(new SourceRunItemView(
                        asString(entry.get("sourceRecordId")), asString(entry.get("title")),
                        asString(entry.get("status")), asString(entry.get("submissionId")),
                        asString(entry.get("revisionId")), asString(entry.get("error"))));
            }
            return items;
        } catch (RuntimeException e) {
            log.warn("同步运行逐项结果解析失败: runItems err={}", e.getMessage());
            return List.of();
        }
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    private static boolean cancelled(TaskContext ctx) {
        return Thread.currentThread().isInterrupted() || (ctx != null && ctx.isCancelled());
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }

    private Object lock(String key) {
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }

    /** 取消/中断信号（区别于来源失败的异常路径）。 */
    private static final class SyncCancelled extends RuntimeException {
    }
}
