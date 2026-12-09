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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-12：顺序执行、失败暂停、非必要跳过、成功步骤复用与产物落库。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAnalysisExecutionServiceTest {

    @Mock KnowledgeAnalysisRunRepository runs;
    @Mock KnowledgeAnalysisStepRunRepository stepRuns;
    @Mock KnowledgeMaterialRevisionRepository revisions;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeArtifactService artifactService;
    @Mock KnowledgeAnalysisPluginRegistry registry;
    @Mock ObjectProvider<TaskSubmitter> taskSubmitter;
    @Mock KnowledgeAuthorizationService authorization;
    @Mock KnowledgeClassificationSuggestionService classificationSuggestions;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Map<String, KnowledgeAnalysisRunEntity> runMap = new LinkedHashMap<>();
    private final List<KnowledgeAnalysisStepRunEntity> stepRows = new ArrayList<>();
    private final Map<String, KnowledgeArtifactEntity> artifactRows = new LinkedHashMap<>();
    private final AtomicInteger artifactSeq = new AtomicInteger();

    private KnowledgeAnalysisExecutionService service;

    private static final TaskContext CTX = new TaskContext() {
        @Override public String taskId() { return "task_1"; }
        @Override public String runId() { return "run_1"; }
        @Override public int runSeq() { return 1; }
        @Override public int attempt() { return 1; }
        @Override public void log(String line) { }
        @Override public void progress(String message) { }
        @Override public boolean isCancelled() { return false; }
    };

    @BeforeEach
    void setUp() {
        when(runs.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(runMap.get(inv.getArgument(0))));
        when(runs.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisRunEntity r = inv.getArgument(0);
            runMap.put(r.getId(), r);
            return r;
        });
        when(stepRuns.findByRunIdOrderByStepOrderAsc(anyString())).thenAnswer(inv -> stepRows.stream()
                .filter(s -> s.getRunId().equals(inv.getArgument(0)))
                .sorted(Comparator.comparingInt(KnowledgeAnalysisStepRunEntity::getStepOrder))
                .toList());
        when(stepRuns.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(stepRuns.findTop5ByInputFingerprintAndStatusOrderByFinishedAtDesc(anyString(), anyString()))
                .thenAnswer(inv -> stepRows.stream()
                        .filter(s -> Objects.equals(s.getInputFingerprint(), inv.getArgument(0)))
                        .filter(s -> Objects.equals(s.getStatus(), inv.getArgument(1)))
                        .sorted(Comparator.comparing(
                                KnowledgeAnalysisStepRunEntity::getFinishedAt,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                        .limit(5).toList());
        when(stepRuns.findPriorExecutions(anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> {
                    String revisionId = inv.getArgument(0);
                    String stepKey = inv.getArgument(1);
                    String excludeId = inv.getArgument(2);
                    return stepRows.stream()
                            .filter(s -> !s.getId().equals(excludeId))
                            .filter(s -> Objects.equals(s.getStepKey(), stepKey))
                            .filter(s -> s.getInputFingerprint() != null)
                            .filter(s -> {
                                KnowledgeAnalysisRunEntity r = runMap.get(s.getRunId());
                                return r != null && Objects.equals(r.getRevisionId(), revisionId);
                            })
                            .sorted(Comparator.comparing(
                                    KnowledgeAnalysisStepRunEntity::getFinishedAt,
                                    Comparator.nullsLast(Comparator.reverseOrder())))
                            .limit(1).toList();
                });
        when(revisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(revisionMap.get(inv.getArgument(0))));
        when(materials.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(materialMap.get(inv.getArgument(0))));
        when(artifactService.latestReadable(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(baseArtifact.get(inv.getArgument(0))));
        when(artifactService.recordStepOutput(any(), anyString(), anyInt(), anyString(), anyString()))
                .thenAnswer(inv -> {
                    KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
                    artifact.setId("art_" + artifactSeq.incrementAndGet());
                    artifact.setStepRunId(inv.getArgument(1));
                    artifact.setBody(inv.getArgument(3));
                    artifact.setInputDigest(inv.getArgument(4));
                    artifact.setAttemptCount(inv.getArgument(2));
                    artifactRows.put(inv.getArgument(1), artifact);
                    return artifact;
                });
        when(artifactService.stepArtifact(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(artifactRows.get(inv.getArgument(0))));
        when(taskSubmitter.getIfAvailable()).thenReturn(null);
        when(authorization.canReadRevisionAs(anyString(), any())).thenReturn(true);
        materialMap.put("mat_1", material("mat_1"));

        service = new KnowledgeAnalysisExecutionService(runs, stepRuns, revisions, materials,
                artifactService, registry, taskSubmitter, authorization,
                classificationSuggestions, mapper);
    }

    private final Map<String, KnowledgeMaterialRevisionEntity> revisionMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeArtifactEntity> baseArtifact = new LinkedHashMap<>();
    private final Map<String, KnowledgeMaterialEntity> materialMap = new LinkedHashMap<>();

    @Test
    void executesStepsInOrderAndPersistsArtifactsWithFingerprint() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello world");
        List<AnalysisStepInput> seen = new ArrayList<>();
        FakePlugin first = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_SECTION_MAP),
                input -> {
                    seen.add(input);
                    return new AnalysisStepResult("{\"sectionCount\":1}", Map.of(
                            AnalysisContracts.OUTPUT_SECTION_MAP, List.of(Map.of("ref", "s1"))));
                });
        FakePlugin second = new FakePlugin("p2", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> {
                    seen.add(input);
                    return AnalysisStepResult.of("{\"summary\":\"ok\"}");
                });
        step("s1", 1, "p1", "1", true, 2);
        step("s2", 2, "p2", "1", true, 2);

        service.executeRun("run_1", CTX);

        KnowledgeAnalysisRunEntity run = runMap.get("run_1");
        assertThat(run.getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
        assertThat(run.getFinishedAt()).isNotNull();
        KnowledgeAnalysisStepRunEntity s1 = stepBy("s1");
        KnowledgeAnalysisStepRunEntity s2 = stepBy("s2");
        assertThat(s1.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(s1.getAttempts()).isEqualTo(1);
        assertThat(s1.getInputFingerprint()).hasSize(64);
        assertThat(s1.getArtifactId()).isEqualTo("art_1");
        assertThat(s2.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(artifactRows.get("s1").getInputDigest()).isEqualTo(s1.getInputFingerprint());
        // 第二步能读到第一步产物
        assertThat(seen).hasSize(2);
        assertThat(seen.get(1).outputs()).containsKey(AnalysisContracts.OUTPUT_SECTION_MAP);
    }

    @Test
    void requiredFailureRetriesThenPausesDependents() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin failing = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> {
                    throw new IllegalArgumentException("插件炸了");
                });
        FakePlugin downstream = new FakePlugin("p2", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{}"));
        step("s1", 1, "p1", "1", true, 2);
        step("s2", 2, "p2", "1", true, 1);

        assertThatThrownBy(() -> service.executeRun("run_1", CTX))
                .isInstanceOf(NonRetryableTaskException.class)
                .hasMessageContaining("必要步骤");

        assertThat(stepBy("s1").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        assertThat(stepBy("s1").getAttempts()).isEqualTo(2);
        assertThat(stepBy("s1").getError()).contains("插件炸了");
        assertThat(stepBy("s2").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED);
        assertThat(stepBy("s2").getError()).contains("前序步骤失败");
        assertThat(downstream.calls()).isZero();
        assertThat(runMap.get("run_1").getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_FAILED);
        assertThat(runMap.get("run_1").getError()).contains("必要步骤");
    }

    @Test
    void optionalFailureSkipsWithReasonAndContinues() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{}"));
        new FakePlugin("p2", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> {
                    throw new IllegalStateException("可选步骤炸了");
                });
        new FakePlugin("p3", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"done\":true}"));
        step("s1", 1, "p1", "1", true, 1);
        step("s2", 2, "p2", "1", false, 1);
        step("s3", 3, "p3", "1", true, 1);

        service.executeRun("run_1", CTX);

        assertThat(stepBy("s2").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED);
        assertThat(stepBy("s2").getError()).contains("非必要步骤执行失败").contains("可选步骤炸了");
        assertThat(stepBy("s3").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(runMap.get("run_1").getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    @Test
    void reusesSucceededStepWithoutRerunning() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin first = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"cached\":true}"));
        FakePlugin second = new FakePlugin("p2", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"x\":1}"));
        step("s1", 1, "p1", "1", true, 1);
        step("s2", 2, "p2", "1", true, 1);

        service.executeRun("run_1", CTX);
        String artifactId = stepBy("s1").getArtifactId();
        runMap.get("run_1").setStatus(KnowledgeAnalysisRunEntity.STATUS_RUNNING);

        service.executeRun("run_1", CTX);

        assertThat(first.calls()).isEqualTo(1);
        assertThat(second.calls()).isEqualTo(1);
        assertThat(stepBy("s1").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(stepBy("s1").getArtifactId()).isEqualTo(artifactId);
        assertThat(stepBy("s1").getInvalidatedReason()).isNull();
        assertThat(stepBy("s2").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(runMap.get("run_1").getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    // ---------------- FR-18 输入指纹复用与受影响重算 ----------------

    @Test
    void crossTaskReuseCopiesPriorSuccessfulArtifactWithoutExecuting() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin plugin = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"v\":1}"));
        step("s1", 1, "p1", "1", true, 1);

        service.executeRun("run_1", CTX);
        KnowledgeAnalysisStepRunEntity first = stepBy("s1");

        run("run_2", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        KnowledgeAnalysisStepRunEntity second = step("run_2", "s2", 1, "p1", "1", true, 1);

        service.executeRun("run_2", CTX);

        assertThat(plugin.calls()).isEqualTo(1);
        assertThat(second.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(second.getReuseSourceStepRunId()).isEqualTo("s1");
        assertThat(second.getAttempts()).isZero();
        assertThat(second.getInvalidatedReason()).isNull();
        assertThat(second.getOutputsJson()).isEqualTo(first.getOutputsJson());
        assertThat(artifactRows.get("s2").getBody()).isEqualTo("{\"v\":1}");
        assertThat(runMap.get("run_2").getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    @Test
    void authorizationChangeInvalidatesReuseEvenWhenContentUnchanged() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin plugin = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"v\":1}"));
        step("s1", 1, "p1", "1", true, 1);
        service.executeRun("run_1", CTX);

        // 内容未变，仅授权范围变化：PRIVATE → PROJECT
        materialMap.get("mat_1").setAccessMode(KnowledgeMaterialEntity.ACCESS_PROJECT);
        run("run_2", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        KnowledgeAnalysisStepRunEntity second = step("run_2", "s2", 1, "p1", "1", true, 1);
        second.setStepKey("s1");

        service.executeRun("run_2", CTX);

        assertThat(plugin.calls()).isEqualTo(2);
        assertThat(second.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(second.getReuseSourceStepRunId()).isNull();
        assertThat(second.getInvalidatedReason()).contains("授权范围或敏感级");
        assertThat(runMap.get("run_2").getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    @Test
    void configChangeRecordsReasonAndReruns() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin plugin = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"v\":1}"));
        step("s1", 1, "p1", "1", true, 1);
        service.executeRun("run_1", CTX);

        run("run_2", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        KnowledgeAnalysisStepRunEntity second = step("run_2", "s2", 1, "p1", "1", true, 1);
        second.setStepKey("s1");
        second.setConfigJson("{\"maxSections\":\"1\"}");

        service.executeRun("run_2", CTX);

        assertThat(plugin.calls()).isEqualTo(2);
        assertThat(second.getReuseSourceStepRunId()).isNull();
        assertThat(second.getInvalidatedReason()).contains("步骤配置");
    }

    @Test
    void upstreamOutputChangeInvalidatesDownstreamStep() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        FakePlugin first = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of(input.config().isEmpty()
                        ? "{\"n\":1}" : "{\"n\":2}"));
        FakePlugin second = new FakePlugin("p2", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{\"uses\":\"upstream\"}"));
        step("s1", 1, "p1", "1", true, 1);
        step("s2", 2, "p2", "1", true, 1);
        service.executeRun("run_1", CTX);

        run("run_2", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        KnowledgeAnalysisStepRunEntity secondFirst = step("run_2", "s1b", 1, "p1", "1", true, 1);
        secondFirst.setStepKey("s1");
        secondFirst.setConfigJson("{\"variant\":\"b\"}");
        KnowledgeAnalysisStepRunEntity secondSecond = step("run_2", "s2b", 2, "p2", "1", true, 1);
        secondSecond.setStepKey("s2");

        service.executeRun("run_2", CTX);

        assertThat(first.calls()).isEqualTo(2);
        assertThat(second.calls()).isEqualTo(2);
        assertThat(secondFirst.getInvalidatedReason()).contains("步骤配置");
        // 配置未变的后续步骤因上游产物变化而重算
        assertThat(secondSecond.getReuseSourceStepRunId()).isNull();
        assertThat(secondSecond.getInvalidatedReason()).contains("上游产物");
        assertThat(secondSecond.getInvalidatedReason()).doesNotContain("步骤配置");
    }

    @Test
    void pluginWithoutExecutorFailsWithActionableMessage() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        step("s1", 1, "ai", "1", true, 1);
        when(registry.find("ai", "1")).thenReturn(Optional.of(new MetadataOnlyPlugin("ai", "1")));

        assertThatThrownBy(() -> service.executeRun("run_1", CTX))
                .isInstanceOf(NonRetryableTaskException.class);

        assertThat(stepBy("s1").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        assertThat(stepBy("s1").getError()).contains("插件未提供执行器");
    }

    @Test
    void terminalRunIsIdempotent() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
        FakePlugin plugin = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_ANALYSIS),
                input -> AnalysisStepResult.of("{}"));
        step("s1", 1, "p1", "1", true, 1);

        service.executeRun("run_1", CTX);

        assertThat(plugin.calls()).isZero();
        assertThat(stepBy("s1").getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
    }

    // ---------------- FR-14 多资料 / 授权 ----------------

    @Test
    void multiMaterialRunFeedsAllAuthorizedRevisionsAndPersistsSuggestions() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        revision("rev_2");
        baseArtifact("rev_1", "主资料正文");
        baseArtifact("rev_2", "参考资正文");
        runMap.get("run_1").setInputRevisionIdsJson("[\"rev_1\",\"rev_2\"]");
        List<AnalysisStepInput> seen = new ArrayList<>();
        new FakePlugin("p1", "1",
                List.of(AnalysisContracts.OUTPUT_SUMMARY, AnalysisContracts.OUTPUT_CLASSIFICATION),
                input -> {
                    seen.add(input);
                    return new AnalysisStepResult("{\"summary\":\"s\"}",
                            Map.of(AnalysisContracts.OUTPUT_CLASSIFICATION,
                                    Map.of("businessDomains", List.of("OPS"),
                                            "contentTypes", List.of())),
                            null, null, "{}");
                });
        step("s1", 1, "p1", "1", true, 1);

        service.executeRun("run_1", CTX);

        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).materials())
                .extracting(AnalysisStepInput.MaterialInput::revisionId)
                .containsExactly("rev_1", "rev_2");
        assertThat(seen.get(0).materials().get(1).text()).isEqualTo("参考资正文");
        assertThat(seen.get(0).materials().get(0).parseError()).isNull();
        verify(classificationSuggestions).suggest(eq("rev_1"), any());
        assertThat(runMap.get("run_1").getStatus())
                .isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    @Test
    void unparsedSecondaryMaterialIsMarkedAsParseErrorNotFatal() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        revision("rev_2");
        baseArtifact("rev_1", "主资料正文");
        // rev_2 没有基础解析产物
        runMap.get("run_1").setInputRevisionIdsJson("[\"rev_1\",\"rev_2\"]");
        List<AnalysisStepInput> seen = new ArrayList<>();
        new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_SUMMARY), input -> {
            seen.add(input);
            return AnalysisStepResult.of("{\"summary\":\"s\"}");
        });
        step("s1", 1, "p1", "1", true, 1);

        service.executeRun("run_1", CTX);

        assertThat(seen.get(0).materials().get(1).parseError()).contains("缺少基础解析产物");
        assertThat(runMap.get("run_1").getStatus())
                .isEqualTo(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
    }

    @Test
    void deniedReadFailsRunBeforeAnyPluginExecution() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        when(authorization.canReadRevisionAs("rev_1", "alice")).thenReturn(false);
        FakePlugin plugin = new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_SUMMARY),
                input -> AnalysisStepResult.of("{}"));
        step("s1", 1, "p1", "1", true, 1);

        assertThatThrownBy(() -> service.executeRun("run_1", CTX))
                .isInstanceOf(NonRetryableTaskException.class)
                .hasMessageContaining("资料权限校验失败");

        assertThat(plugin.calls()).isZero();
        assertThat(runMap.get("run_1").getStatus())
                .isEqualTo(KnowledgeAnalysisRunEntity.STATUS_FAILED);
    }

    @Test
    void permissionRevokedBeforePersistDiscardsStepOutput() {
        run("run_1", "rev_1", KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        revision("rev_1");
        baseArtifact("rev_1", "hello");
        // 读取前通过，落库前被收回
        when(authorization.canReadRevisionAs("rev_1", "alice")).thenReturn(true, false);
        new FakePlugin("p1", "1", List.of(AnalysisContracts.OUTPUT_SUMMARY),
                input -> AnalysisStepResult.of("{\"summary\":\"s\"}"));
        step("s1", 1, "p1", "1", true, 1);

        assertThatThrownBy(() -> service.executeRun("run_1", CTX))
                .isInstanceOf(NonRetryableTaskException.class);

        assertThat(stepBy("s1").getError()).contains("资料权限已收回");
        assertThat(stepBy("s1").getStatus())
                .isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        assertThat(artifactRows).isEmpty();
    }

    // ---------------- 工具 ----------------

    private void run(String id, String revisionId, String status) {
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId(id);
        run.setRevisionId(revisionId);
        run.setMaterialId("mat_1");
        run.setMode(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        run.setSelectionSource(KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        run.setStatus(status);
        run.setCreatedBy("alice");
        runMap.put(id, run);
    }

    private KnowledgeMaterialEntity material(String id) {
        KnowledgeMaterialEntity material = new KnowledgeMaterialEntity();
        material.setId(id);
        material.setAccessMode(KnowledgeMaterialEntity.ACCESS_PRIVATE);
        material.setSensitivity(KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED);
        return material;
    }

    private void revision(String id) {
        KnowledgeMaterialRevisionEntity revision = new KnowledgeMaterialRevisionEntity();
        revision.setId(id);
        revision.setMaterialId("mat_1");
        revision.setRevisionNo(1);
        revision.setTitle("标题");
        revision.setFormat("TEXT");
        revision.setContentDigest("digest-1");
        revisionMap.put(id, revision);
    }

    private void baseArtifact(String revisionId, String body) {
        KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
        artifact.setId("art_base");
        artifact.setRevisionId(revisionId);
        artifact.setBody(body);
        artifact.setOutlineJson("[{\"ref\":\"s1\",\"label\":\"S1\",\"start\":0}]");
        baseArtifact.put(revisionId, artifact);
    }

    private KnowledgeAnalysisStepRunEntity step(String id, int order, String pluginId,
                                                String pluginVersion, boolean required,
                                                int maxAttempts) {
        return step("run_1", id, order, pluginId, pluginVersion, required, maxAttempts);
    }

    private KnowledgeAnalysisStepRunEntity step(String runId, String id, int order, String pluginId,
                                                String pluginVersion, boolean required,
                                                int maxAttempts) {
        KnowledgeAnalysisStepRunEntity step = new KnowledgeAnalysisStepRunEntity();
        step.setId(id);
        step.setRunId(runId);
        step.setStepKey(id);
        step.setName(id);
        step.setStepOrder(order);
        step.setPluginId(pluginId);
        step.setPluginVersion(pluginVersion);
        step.setPluginType(AnalysisContracts.TYPE_STRUCTURED);
        step.setConfigJson("{}");
        step.setRequired(required);
        step.setMaxAttempts(maxAttempts);
        step.setStatus(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
        stepRows.add(step);
        return step;
    }

    private KnowledgeAnalysisStepRunEntity stepBy(String id) {
        return stepRows.stream().filter(s -> s.getId().equals(id)).findFirst().orElseThrow();
    }

    private KnowledgeArtifactEntity artifact(String id, String stepRunId, String body) {
        KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
        artifact.setId(id);
        artifact.setStepRunId(stepRunId);
        artifact.setBody(body);
        return artifact;
    }

    private void register(FakePlugin plugin) {
        when(registry.find(plugin.pluginId(), plugin.version())).thenReturn(Optional.of(plugin));
    }

    private final class FakePlugin implements KnowledgeAnalysisPlugin, KnowledgeAnalysisStepExecutor {
        private final String id;
        private final String version;
        private final List<String> produced;
        private final Function<AnalysisStepInput, AnalysisStepResult> fn;
        private int calls;

        private FakePlugin(String id, String version, List<String> produced,
                           Function<AnalysisStepInput, AnalysisStepResult> fn) {
            this.id = id;
            this.version = version;
            this.produced = produced;
            this.fn = fn;
            register(this);
        }

        @Override public String pluginId() { return id; }
        @Override public String version() { return version; }
        @Override public String type() { return AnalysisContracts.TYPE_STRUCTURED; }
        @Override public List<String> producedOutputs() { return produced; }

        @Override
        public AnalysisStepResult execute(AnalysisStepInput input) {
            calls++;
            return fn.apply(input);
        }

        int calls() {
            return calls;
        }
    }

    private record MetadataOnlyPlugin(String pluginId, String version)
            implements KnowledgeAnalysisPlugin {
        @Override public String type() { return AnalysisContracts.TYPE_AI; }
    }
}
