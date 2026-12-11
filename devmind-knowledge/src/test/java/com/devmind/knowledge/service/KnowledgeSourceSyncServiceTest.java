package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceInstanceView;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.model.KnowledgeSourceRunEntity;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import com.devmind.knowledge.repo.KnowledgeSourceRunRepository;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskOptions;
import com.devmind.task.api.TaskSubmitter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.support.TransactionOperations;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * KnowledgeSourceSyncService：运行登记/执行/游标连续推进/重试（内存桩，无 Spring 容器）。
 */
class KnowledgeSourceSyncServiceTest {

    private final List<KnowledgeSourceRunEntity> runStore = new ArrayList<>();
    private final List<String> submittedPayloads = new ArrayList<>();
    private final List<IngestCommand> ingested = new ArrayList<>();

    private KnowledgeSourceInstanceRepository sources;
    private KnowledgeSourceRunRepository runs;
    private KnowledgeSourceService sourceService;
    private KnowledgeIngestService ingest;
    private DemoPlugin plugin;
    private KnowledgeSourceSyncService service;
    private KnowledgeSourceInstanceEntity instance;
    private ObjectProvider<TaskSubmitter> provider;

    @BeforeEach
    void setUp() {
        runStore.clear();
        submittedPayloads.clear();
        ingested.clear();

        instance = new KnowledgeSourceInstanceEntity();
        instance.setId("src_1");
        instance.setPluginId("demo");
        instance.setPluginVersion("1");
        instance.setSourceKey("S1");
        instance.setName("演示来源");
        instance.setStatus(KnowledgeSourceInstanceEntity.STATUS_ACTIVE);
        instance.setUpdatedAt(Instant.parse("2026-01-01T00:00:00Z"));

        sources = mock(KnowledgeSourceInstanceRepository.class);
        when(sources.findById("src_1")).thenReturn(Optional.of(instance));
        when(sources.advanceCursor(anyString(), anyInt(), nullable(String.class),
                nullable(Instant.class), nullable(String.class), any(Instant.class))).thenAnswer(inv -> {
            if (!Objects.equals(instance.getConfigVersion(), inv.getArgument(1))
                    || !Objects.equals(instance.getSyncCursor(), inv.getArgument(2))
                    || !Objects.equals(instance.getUpdatedAt(), inv.getArgument(3))) {
                return 0;
            }
            instance.setSyncCursor(inv.getArgument(4));
            instance.setUpdatedAt(inv.getArgument(5));
            return 1;
        });

        runs = mock(KnowledgeSourceRunRepository.class);
        doAnswer(inv -> {
            KnowledgeSourceRunEntity run = inv.getArgument(0);
            runStore.removeIf(r -> r.getId().equals(run.getId()));
            runStore.add(run);
            return run;
        }).when(runs).save(any());
        when(runs.findById(anyString())).thenAnswer(inv -> runStore.stream()
                .filter(r -> r.getId().equals(inv.getArgument(0))).findFirst());
        doAnswer(inv -> {
            runs.findById(inv.getArgument(0)).orElseThrow().setTaskId(inv.getArgument(1));
            return null;
        }).when(runs).setTaskId(anyString(), anyString());
        when(runs.existsBySourceInstanceIdAndStatus(anyString(), anyString()))
                .thenAnswer(inv -> runStore.stream().anyMatch(r ->
                        r.getSourceInstanceId().equals(inv.getArgument(0))
                                && r.getStatus().equals(inv.getArgument(1))));
        when(runs.findBySourceInstanceIdOrderByStartedAtDesc(anyString()))
                .thenAnswer(inv -> runStore.stream()
                        .filter(r -> r.getSourceInstanceId().equals(inv.getArgument(0)))
                        .sorted((a, b) -> b.getStartedAt().compareTo(a.getStartedAt()))
                        .toList());

        plugin = new DemoPlugin();
        sourceService = mock(KnowledgeSourceService.class);
        when(sourceService.requireInstance("src_1")).thenReturn(instance);
        when(sourceService.requirePlugin(instance)).thenReturn(plugin);
        when(sourceService.decryptedConfig(instance)).thenReturn(Map.of());
        when(sourceService.get("src_1")).thenReturn(new SourceInstanceView(
                "src_1", "demo", "1", "S1", "演示来源",
                KnowledgeSourceInstanceEntity.STATUS_ACTIVE,
                KnowledgeSourceInstanceEntity.TRIGGER_MANUAL, "tester", 1, null,
                null, null, null, "{}", "{}", false, null, null));

        ingest = mock(KnowledgeIngestService.class);
        doAnswer(inv -> {
            IngestCommand cmd = inv.getArgument(0);
            ingested.add(cmd);
            return new ReceiptView("sub_" + ingested.size(), "src_1", cmd.sourceRecordId(),
                    "mat_1", "rev_1", 1, cmd.sourceRevision(), "REGISTERED", "OK", false,
                    null, null, null, null);
        }).when(ingest).submitAs(any(), anyString());

        KnowledgeProperties props = new KnowledgeProperties();
        props.setCollectBatchSize(100);

        TaskSubmitter submitter = (type, payload, opts) -> {
            submittedPayloads.add(payload);
            return "task_1";
        };
        provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(submitter);

        service = new KnowledgeSourceSyncService(sources, runs, sourceService, ingest,
                props, provider, new ObjectMapper(), TransactionOperations.withoutTransaction());
    }

    @Test
    void triggerRunRegistersAndSubmitsTask() {
        var view = service.triggerRun("src_1", "tester");
        assertEquals(KnowledgeSourceRunEntity.STATUS_RUNNING, view.status());
        assertEquals(KnowledgeSourceInstanceEntity.TRIGGER_MANUAL, view.triggerMode());
        assertEquals(1, submittedPayloads.size());
        KnowledgeSourceRunEntity run = runStore.get(0);
        assertEquals("task_1", run.getTaskId());
        assertEquals("tester", run.getCreatedBy());
    }

    @Test
    void triggerRejectsSecondRunningRun() {
        service.triggerRun("src_1", "tester");
        DevMindException e = assertThrows(DevMindException.class, () -> service.triggerRun("src_1", "tester"));
        assertEquals("CONFLICT", e.getErrorCode().name());
    }

    @Test
    void executeRunAdvancesCursorAndRegistersItems() {
        plugin.items = List.of(
                item("r1", "c1"), item("r2", "c2"), item("r3", "c3"));
        String runId = service.triggerRun("src_1", "tester").id();
        service.executeRun(runId, ctx());

        KnowledgeSourceRunEntity run = runStore.get(0);
        assertEquals(KnowledgeSourceRunEntity.STATUS_SUCCESS, run.getStatus());
        assertEquals(3, run.getTotalCount());
        assertEquals(3, run.getReceivedCount());
        assertEquals("c3", run.getCursorAfter());
        assertEquals("c3", instance.getSyncCursor());
        assertEquals(3, ingested.size());
        assertTrue(ingested.get(0).submissionKey().startsWith("sync:"));
        assertEquals("demo", ingested.get(0).sourceType());
    }

    @Test
    void submitFailureReleasesSourceForRetry() {
        TaskSubmitter broken = (type, payload, opts) -> { throw new IllegalStateException("offline"); };
        TaskSubmitter recovered = (type, payload, opts) -> "task_2";
        when(provider.getIfAvailable()).thenReturn(broken, recovered);

        assertThrows(DevMindException.class, () -> service.triggerRun("src_1", "tester"));
        var failed = runStore.getFirst();
        assertEquals(KnowledgeSourceRunEntity.STATUS_FAILED, failed.getStatus());
        assertNotNull(failed.getFinishedAt());

        var retry = service.retryRun("src_1", failed.getId(), "tester");
        assertEquals(KnowledgeSourceRunEntity.STATUS_RUNNING, retry.status());
        assertEquals("task_2", runStore.getLast().getTaskId());
        service.executeRun(failed.getId(), ctx());
        assertTrue(ingested.isEmpty());
    }

    @Test
    void runningSyncDoesNotOverwriteResetCursor() {
        instance.setSyncCursor("old");
        plugin.items = List.of(item("r1", "c1"));
        doAnswer(inv -> {
            instance.setSyncCursor(null);
            instance.setConfigVersion(2);
            instance.setUpdatedAt(Instant.parse("2026-02-01T00:00:00Z"));
            return new ReceiptView("sub_1", "src_1", "r1", "mat_1", "rev_1", 1,
                    null, "REGISTERED", "OK", false, null, null, null, null);
        }).when(ingest).submitAs(any(), anyString());

        var run = service.triggerRun("src_1", "tester");
        service.executeRun(run.id(), ctx());
        assertEquals("c1", runStore.getFirst().getCursorAfter());
        assertNull(instance.getSyncCursor());
    }

    @Test
    void queuedRunRejectsSourceChangesBeforeCollecting() {
        plugin.items = List.of(item("r1", "c1"));
        var run = service.triggerRun("src_1", "tester");
        instance.setSyncCursor("operator");
        instance.setUpdatedAt(Instant.parse("2026-02-01T00:00:00Z"));

        assertThrows(RuntimeException.class, () -> service.executeRun(run.id(), ctx()));
        assertEquals("operator", instance.getSyncCursor());
        assertTrue(ingested.isEmpty());
    }

    @Test
    void rescansSnapshotAndUsesANewSubmissionKeyForTheSameContent() {
        plugin.rescan = true;
        plugin.items = List.of(item("r1", "c1"));
        var first = service.triggerRun("src_1", "tester");
        service.executeRun(first.id(), ctx());
        assertEquals("c1", instance.getSyncCursor());

        var second = service.triggerRun("src_1", "tester");
        assertNull(second.cursorBefore());
        service.executeRun(second.id(), ctx());
        assertEquals(2, ingested.size());
        assertNotEquals(ingested.get(0).submissionKey(), ingested.get(1).submissionKey());
    }

    @Test
    void failedItemStopsCursorAtContiguousPositionAndRunIsPartial() {
        plugin.items = List.of(item("r1", "c1"), item("r2", "c2"), item("r3", "c3"));
        doAnswer(inv -> {
            IngestCommand cmd = inv.getArgument(0);
            if ("r2".equals(cmd.sourceRecordId())) {
                throw new DevMindException(com.devmind.common.exception.ErrorCode.BAD_REQUEST, "模拟接收失败");
            }
            ingested.add(cmd);
            return new ReceiptView("sub_x", "src_1", cmd.sourceRecordId(),
                    "mat_1", "rev_1", 1, null, "REGISTERED", "OK", false,
                    null, null, null, null);
        }).when(ingest).submitAs(any(), anyString());

        String runId = service.triggerRun("src_1", "tester").id();
        service.executeRun(runId, ctx());

        KnowledgeSourceRunEntity run = runStore.get(0);
        assertEquals(KnowledgeSourceRunEntity.STATUS_PARTIAL, run.getStatus());
        assertEquals(1, run.getFailedCount());
        // r2 失败后 r3 仍被接收，但游标只推进到 r1
        assertEquals("c1", run.getCursorAfter());
        assertEquals("c1", instance.getSyncCursor());
        assertEquals(2, ingested.size());

        // 重试：修正来源后从 c1 继续，r2/r3 本次成功
        String retryId = service.retryRun("src_1", runId, "tester").id();
        assertEquals(2, runStore.size());
        assertEquals(KnowledgeSourceInstanceEntity.TRIGGER_RETRY, runStore.get(1).getTriggerMode());
        assertEquals("c1", runStore.get(1).getCursorBefore());
        assertEquals(runId, runStore.get(1).getRetryOfRunId());
    }

    @Test
    void preFailureItemRecordsFailedWithoutIngestAndLeavesGap() {
        CollectionContracts.CollectItem bad = new CollectionContracts.CollectItem(
                "r2", null, "r2", "MD", null, null, null, null,
                null, null, null, List.of(), List.of(), List.of(), null, "c2",
                "页面正文超过 2MB 上限");
        plugin.items = List.of(item("r1", "c1"), bad, item("r3", "c3"));
        String runId = service.triggerRun("src_1", "tester").id();
        service.executeRun(runId, ctx());

        KnowledgeSourceRunEntity run = runStore.get(0);
        assertEquals(KnowledgeSourceRunEntity.STATUS_PARTIAL, run.getStatus());
        assertEquals(1, run.getFailedCount());
        // preFailure 条目不进入接收网关；游标停在连续确认位置 c1
        assertEquals(2, ingested.size());
        assertEquals("c1", run.getCursorAfter());
        assertEquals("c1", instance.getSyncCursor());
        assertTrue(run.getItemsJson().contains("2MB"));
    }

    @Test
    void retryRejectsRunningOrSuccessRun() {
        plugin.items = List.of(item("r1", "c1"));
        String runId = service.triggerRun("src_1", "tester").id();
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.retryRun("src_1", runId, "tester"));
        assertEquals("CONFLICT", e.getErrorCode().name());

        service.executeRun(runId, ctx());
        e = assertThrows(DevMindException.class, () -> service.retryRun("src_1", runId, "tester"));
        assertEquals("CONFLICT", e.getErrorCode().name());
    }

    @Test
    void pluginFailureFailsRunWithoutTouchingCursor() {
        plugin.failCollect = true;
        String runId = service.triggerRun("src_1", "tester").id();
        assertThrows(RuntimeException.class, () -> service.executeRun(runId, ctx()));

        KnowledgeSourceRunEntity run = runStore.get(0);
        assertEquals(KnowledgeSourceRunEntity.STATUS_FAILED, run.getStatus());
        assertNotNull(run.getError());
        assertEquals(null, run.getCursorAfter());
        assertEquals(null, instance.getSyncCursor());
        assertEquals(0, ingested.size());
    }

    // ---------------- 桩 ----------------

    private static CollectionContracts.CollectItem item(String recordId, String cursor) {
        return new CollectionContracts.CollectItem(recordId, null, "标题-" + recordId, "MD",
                "内容-" + recordId, null, null, null,
                null, null, null, List.of(), List.of(), List.of(), null, cursor);
    }


    private static TaskContext ctx() {
        return new TaskContext() {
            @Override
            public String taskId() {
                return "task_1";
            }

            @Override
            public String runId() {
                return "trun_1";
            }

            @Override
            public int runSeq() {
                return 1;
            }

            @Override
            public int attempt() {
                return 1;
            }

            @Override
            public void log(String line) {
            }

            @Override
            public void progress(String message) {
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
    }

    /** 演示采集插件：config 驱动条目、可模拟整体失败。 */
    private static final class DemoPlugin implements KnowledgeCollectionPlugin {
        private List<CollectionContracts.CollectItem> items = List.of();
        private boolean failCollect;
        private boolean rescan;

        @Override
        public String pluginId() {
            return "demo";
        }

        @Override
        public String version() {
            return "1";
        }

        @Override
        public boolean rescanOnNewRun() {
            return rescan;
        }

        @Override
        public CollectionContracts.TestResult testConnection(Map<String, String> config) {
            return CollectionContracts.TestResult.ok("ok");
        }

        @Override
        public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
            return new CollectionContracts.PreviewResult(List.of(), false, null);
        }

        @Override
        public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
            if (failCollect) {
                throw new DevMindException(com.devmind.common.exception.ErrorCode.INTERNAL, "来源不可达");
            }
            return new CollectionContracts.CollectResult(items, false);
        }
    }
}
