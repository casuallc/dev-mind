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
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import com.devmind.task.api.TaskSubmitter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-19：批量发起逐项校验/去重、部分失败不包装成功、按条目重试、批次终态。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAnalysisBatchServiceTest {

    @Mock KnowledgeAnalysisBatchRepository batches;
    @Mock KnowledgeAnalysisBatchItemRepository items;
    @Mock KnowledgeAnalysisRunRepository runs;
    @Mock KnowledgeAnalysisTemplateVersionRepository versions;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeMaterialRevisionRepository revisions;
    @Mock KnowledgeAnalysisRunService runService;
    @Mock KnowledgeAnalysisExecutionService executionService;
    @Mock KnowledgeAnalysisTemplateService templateService;
    @Mock KnowledgeAuthorizationService authorization;
    @Mock IdentityService identityService;
    @Mock KnowledgeAuditService audit;
    @Mock ObjectProvider<TaskSubmitter> taskSubmitter;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final KnowledgeProperties props = new KnowledgeProperties();
    private final Map<String, KnowledgeAnalysisBatchEntity> batchMap = new ConcurrentHashMap<>();
    private final Map<String, KnowledgeAnalysisBatchItemEntity> itemMap = new ConcurrentHashMap<>();
    private final Map<String, KnowledgeAnalysisRunEntity> runMap = new ConcurrentHashMap<>();
    private final Map<String, KnowledgeMaterialEntity> materialMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeMaterialRevisionEntity> revisionMap = new LinkedHashMap<>();
    private KnowledgeAnalysisTemplateVersionEntity version;

    private KnowledgeAnalysisBatchService service;

    @BeforeEach
    void setUp() {
        version = new KnowledgeAnalysisTemplateVersionEntity();
        version.setId("vt_1");
        version.setTemplateId("t_1");
        version.setTemplateKey("guide");
        version.setVersion(3);
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);

        when(batches.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisBatchEntity b = inv.getArgument(0);
            batchMap.put(b.getId(), b);
            return b;
        });
        when(batches.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(batchMap.get(inv.getArgument(0))));
        when(items.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisBatchItemEntity i = inv.getArgument(0);
            itemMap.put(i.getId(), i);
            return i;
        });
        when(items.findByBatchIdOrderByPositionAsc(anyString())).thenAnswer(inv -> itemMap.values()
                .stream().filter(i -> i.getBatchId().equals(inv.getArgument(0)))
                .sorted(Comparator.comparingInt(KnowledgeAnalysisBatchItemEntity::getPosition))
                .toList());
        when(items.countByBatchId(anyString())).thenAnswer(inv -> itemMap.values().stream()
                .filter(i -> i.getBatchId().equals(inv.getArgument(0))).count());
        when(runs.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(runMap.get(inv.getArgument(0))));
        when(runs.findAllById(any())).thenAnswer(inv -> {
            List<KnowledgeAnalysisRunEntity> out = new ArrayList<>();
            for (String id : (Iterable<String>) inv.getArgument(0)) {
                if (runMap.containsKey(id)) {
                    out.add(runMap.get(id));
                }
            }
            return out;
        });
        when(versions.findById(anyString()))
                .thenAnswer(inv -> "vt_1".equals(inv.getArgument(0)) ? Optional.of(version) : Optional.empty());
        when(materials.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(materialMap.get(inv.getArgument(0))));
        when(revisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(revisionMap.get(inv.getArgument(0))));
        when(revisions.findFirstByMaterialIdOrderByRevisionNoDesc(anyString())).thenAnswer(inv ->
                revisionMap.values().stream()
                        .filter(r -> r.getMaterialId().equals(inv.getArgument(0)))
                        .max(Comparator.comparingInt(KnowledgeMaterialRevisionEntity::getRevisionNo)));
        when(runService.requirePublishedVersion(anyString())).thenReturn(version);
        when(authorization.canReadMaterialAs(any(), anyString())).thenReturn(true);
        when(authorization.isAdmin()).thenReturn(false);
        when(identityService.currentActor()).thenReturn("alice");
        when(templateService.stepsOf(any())).thenReturn(List.of());

        service = new KnowledgeAnalysisBatchService(batches, items, runs, versions, materials,
                revisions, runService, executionService, templateService, authorization,
                identityService, audit, props, taskSubmitter, mapper);
    }

    @Test
    void createDedupesTargetsAndRecordsSkippedReasons() {
        material("m1", "资料一");
        revision("rev_ok", "m1", "资料一", 1);
        material("m2", "资料二");
        revision("rev_m2", "m2", "资料二", 1);
        material("m3", "资料三");
        when(authorization.canReadMaterialAs(any(), anyString())).thenAnswer(inv ->
                !"m2".equals(((KnowledgeMaterialEntity) inv.getArgument(0)).getId()));

        AnalysisBatchDetailView created = service.create("vt_1",
                List.of("rev_ok", "rev_missing", "rev_ok"),
                List.of("m1", "m2", "m3"), null, 3);

        AnalysisBatchSummaryView summary = created.batch();
        assertThat(summary.status()).isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_QUEUED);
        assertThat(summary.concurrency()).isEqualTo(3);
        assertThat(summary.total()).isEqualTo(4);
        assertThat(summary.pending()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(3);
        assertThat(summary.retryable()).isFalse();
        // 逐项清单必须带跳过原因（读取失败/无修订/无权限）
        assertThat(created.items()).extracting(AnalysisBatchItemView::revisionId)
                .containsExactly("rev_ok", "rev_missing", null, null);
        assertThat(created.items().get(1).reason()).contains("无权读取");
        assertThat(created.items().get(2).reason()).contains("无权读取");
        assertThat(created.items().get(3).reason()).contains("暂无可用修订");
        assertThat(items.findByBatchIdOrderByPositionAsc(summary.id())).hasSize(4);
    }

    @Test
    void createWithNoExecutableItemFinishesFailedWithoutDispatch() {
        when(authorization.canReadMaterialAs(any(), anyString())).thenReturn(false);

        AnalysisBatchDetailView created = service.create("vt_1", List.of("rev_missing"),
                null, "全部失败", null);

        assertThat(created.batch().status()).isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_FAILED);
        assertThat(created.batch().error()).contains("全部条目在发起前即被跳过");
        assertThat(created.batch().finishedAt()).isNotNull();
        assertThat(created.items()).hasSize(1);
        assertThat(created.items().get(0).status())
                .isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);
    }

    @Test
    void executeBatchMarksPartialWhenSomeItemsFailOrSkip() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_QUEUED, 2);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_PENDING, null);
        item("i2", "b1", 1, "rev_2", KnowledgeAnalysisBatchItemEntity.STATUS_PENDING, null);
        item("i3", "b1", 2, null, KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED, "无可用修订");
        run("run_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        run("run_2", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        when(runService.createRunForBatch("rev_1", "vt_1", "alice"))
                .thenReturn(runMap.get("run_1"));
        when(runService.createRunForBatch("rev_2", "vt_1", "alice"))
                .thenReturn(runMap.get("run_2"));
        doAnswer(inv -> {
            String runId = inv.getArgument(0);
            KnowledgeAnalysisRunEntity run = runMap.get(runId);
            if ("run_2".equals(runId)) {
                run.setStatus(KnowledgeAnalysisRunEntity.STATUS_FAILED);
                run.setError("必要步骤「结构整理」失败: 插件炸了");
                throw new NonRetryableTaskException("必要步骤失败");
            }
            run.setStatus(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
            return null;
        }).when(executionService).executeRun(anyString(), nullable(TaskContext.class));

        service.executeBatch("b1", null);

        KnowledgeAnalysisBatchEntity batch = batchMap.get("b1");
        assertThat(batch.getStatus()).isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_PARTIAL);
        assertThat(batch.getError()).contains("成功 1/3").contains("失败 1").contains("跳过 1");
        assertThat(itemMap.get("i1").getStatus()).isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED);
        assertThat(itemMap.get("i1").getAttempts()).isEqualTo(1);
        assertThat(itemMap.get("i1").getRunId()).isEqualTo("run_1");
        assertThat(itemMap.get("i2").getStatus()).isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
        assertThat(itemMap.get("i2").getReason()).contains("插件炸了");
        assertThat(itemMap.get("i3").getStatus()).isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED);

        AnalysisBatchSummaryView summary = service.detail("b1").batch();
        assertThat(summary.succeeded()).isEqualTo(1);
        assertThat(summary.failed()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(summary.retryable()).isTrue();
        assertThat(service.detail("b1").items()).extracting(AnalysisBatchItemView::runStatus)
                .containsExactly("SUCCEEDED", "FAILED", null);
    }

    @Test
    void executeBatchAllSucceededIsFullSuccess() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_QUEUED, 1);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_PENDING, null);
        run("run_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        when(runService.createRunForBatch("rev_1", "vt_1", "alice"))
                .thenReturn(runMap.get("run_1"));
        doAnswer(inv -> {
            runMap.get(inv.getArgument(0)).setStatus(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
            return null;
        }).when(executionService).executeRun(anyString(), nullable(TaskContext.class));

        service.executeBatch("b1", null);

        assertThat(batchMap.get("b1").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_SUCCEEDED);
        assertThat(batchMap.get("b1").getError()).isNull();
        assertThat(service.detail("b1").batch().retryable()).isFalse();
    }

    @Test
    void executeBatchIsIdempotentForTerminalBatch() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_PARTIAL, 2);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_FAILED, "已失败");

        service.executeBatch("b1", null);

        assertThat(batchMap.get("b1").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_PARTIAL);
        assertThat(itemMap.get("i1").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_FAILED);
    }

    @Test
    void retryResetsFailedAndSkippedOnly() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_PARTIAL, 2);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED, null);
        item("i2", "b1", 1, "rev_2", KnowledgeAnalysisBatchItemEntity.STATUS_FAILED, "失败");
        item("i3", "b1", 2, null, KnowledgeAnalysisBatchItemEntity.STATUS_SKIPPED, "跳过");

        AnalysisBatchDetailView retried = service.retry("b1", null);

        assertThat(retried.batch().status()).isEqualTo(KnowledgeAnalysisBatchEntity.STATUS_QUEUED);
        assertThat(itemMap.get("i1").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED);
        assertThat(itemMap.get("i2").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_PENDING);
        assertThat(itemMap.get("i2").getReason()).isNull();
        assertThat(itemMap.get("i3").getStatus())
                .isEqualTo(KnowledgeAnalysisBatchItemEntity.STATUS_PENDING);
    }

    @Test
    void retryRejectsNonRetryableOrUnknownItems() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_PARTIAL, 2);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_SUCCEEDED, null);

        assertThatThrownBy(() -> service.retry("b1", List.of("i1")))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));
        assertThatThrownBy(() -> service.retry("b1", List.of("nope")))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));
    }

    @Test
    void retryRejectsQueuedOrRunningBatch() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_RUNNING, 2);
        item("i1", "b1", 0, "rev_1", KnowledgeAnalysisBatchItemEntity.STATUS_FAILED, "失败");

        assertThatThrownBy(() -> service.retry("b1", null))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));
    }

    @Test
    void detailHidesBatchOwnedByAnotherUser() {
        batch("b1", KnowledgeAnalysisBatchEntity.STATUS_PARTIAL, 2);
        when(identityService.currentActor()).thenReturn("bob");

        assertThatThrownBy(() -> service.detail("b1"))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.NOT_FOUND));
    }

    // ---------------- fixtures ----------------

    private void batch(String id, String status, int concurrency) {
        KnowledgeAnalysisBatchEntity b = new KnowledgeAnalysisBatchEntity();
        b.setId(id);
        b.setName("批量");
        b.setTemplateId("t_1");
        b.setTemplateKey("guide");
        b.setTemplateVersion(3);
        b.setTemplateVersionId("vt_1");
        b.setConcurrency(concurrency);
        b.setStatus(status);
        b.setCreatedBy("alice");
        b.setCreatedAt(Instant.now());
        batchMap.put(id, b);
    }

    private void item(String id, String batchId, int position, String revisionId,
                      String status, String reason) {
        KnowledgeAnalysisBatchItemEntity i = new KnowledgeAnalysisBatchItemEntity();
        i.setId(id);
        i.setBatchId(batchId);
        i.setPosition(position);
        i.setRevisionId(revisionId);
        i.setMaterialId(revisionId == null ? null : "m_" + revisionId);
        i.setTitle(revisionId);
        i.setStatus(status);
        i.setReason(reason);
        i.setCreatedAt(Instant.now());
        itemMap.put(id, i);
    }

    private void run(String id, String status) {
        KnowledgeAnalysisRunEntity r = new KnowledgeAnalysisRunEntity();
        r.setId(id);
        r.setRevisionId("rev_" + id.substring(id.lastIndexOf('_') + 1));
        r.setStatus(status);
        runMap.put(id, r);
    }

    private void material(String id, String title) {
        KnowledgeMaterialEntity m = new KnowledgeMaterialEntity();
        m.setId(id);
        m.setSourceRecordId(title);
        m.setSourceInstanceId("src");
        m.setMaintainer("alice");
        materialMap.put(id, m);
    }

    private void revision(String id, String materialId, String title, int revisionNo) {
        KnowledgeMaterialRevisionEntity r = new KnowledgeMaterialRevisionEntity();
        r.setId(id);
        r.setMaterialId(materialId);
        r.setTitle(title);
        r.setRevisionNo(revisionNo);
        revisionMap.put(id, r);
    }
}
