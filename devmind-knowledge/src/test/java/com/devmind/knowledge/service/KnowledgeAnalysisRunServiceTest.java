package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRecommendationView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRunView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialDiffView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialView;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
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
import com.devmind.knowledge.service.KnowledgeAnalysisRunService.Selection;
import com.devmind.knowledge.service.KnowledgeAnalysisTemplateService.StepDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-11：选链推荐排序/兼容性、自动选链唯一性、任务与步骤快照固化、重新选链留史。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAnalysisRunServiceTest {

    @Mock KnowledgeAnalysisTemplateRepository templates;
    @Mock KnowledgeAnalysisTemplateVersionRepository versions;
    @Mock KnowledgeAnalysisRunRepository runs;
    @Mock KnowledgeAnalysisStepRunRepository stepRuns;
    @Mock KnowledgeMaterialRevisionRepository revisions;
    @Mock KnowledgeRevisionDomainRepository revisionDomains;
    @Mock KnowledgeRevisionContentTypeRepository revisionContentTypes;
    @Mock KnowledgeAnalysisTemplateService templateService;
    @Mock KnowledgeAnalysisPluginRegistry registry;
    @Mock KnowledgeAccessGateway gateway;
    @Mock IdentityService identityService;
    @Mock KnowledgeAuditService audit;
    @Mock KnowledgeArtifactService artifacts;
    @Mock KnowledgeAnalysisExecutionService executionService;
    @Mock KnowledgeItemRevisionRepository itemRevisions;
    @Mock KnowledgeAnalysisBatchItemRepository batchItems;
    @Mock KnowledgeArtifactRepository artifactRepo;
    @Mock KnowledgeAuthorizationService authorization;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Map<String, KnowledgeAnalysisTemplateEntity> templateMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeAnalysisTemplateVersionEntity> versionMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeAnalysisRunEntity> runMap = new LinkedHashMap<>();
    private final List<KnowledgeAnalysisStepRunEntity> stepRunRows = new ArrayList<>();
    private final Map<String, KnowledgeMaterialRevisionEntity> revisionMap = new LinkedHashMap<>();
    private final List<KnowledgeRevisionDomainEntity> domainRows = new ArrayList<>();
    private final List<KnowledgeRevisionContentTypeEntity> contentTypeRows = new ArrayList<>();

    private KnowledgeAnalysisRunService service;

    @BeforeEach
    void setUp() {
        when(templates.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(templateMap.get(inv.getArgument(0))));
        when(versions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(versionMap.get(inv.getArgument(0))));
        when(versions.findByStatus(anyString())).thenAnswer(inv -> versionMap.values().stream()
                .filter(v -> v.getStatus().equals(inv.getArgument(0))).toList());
        when(templateService.stepsOf(any())).thenReturn(List.of(step()));
        when(registry.find(anyString(), anyString())).thenReturn(Optional.empty());
        when(runs.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisRunEntity r = inv.getArgument(0);
            runMap.put(r.getId(), r);
            return r;
        });
        when(runs.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(runMap.get(inv.getArgument(0))));
        when(runs.findByRevisionIdOrderByCreatedAtDesc(anyString()))
                .thenAnswer(inv -> runMap.values().stream()
                        .filter(r -> r.getRevisionId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparing(KnowledgeAnalysisRunEntity::getCreatedAt).reversed())
                        .toList());
        when(stepRuns.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisStepRunEntity s = inv.getArgument(0);
            stepRunRows.add(s);
            return s;
        });
        when(stepRuns.findByRunIdOrderByStepOrderAsc(anyString())).thenAnswer(inv -> stepRunRows.stream()
                .filter(s -> s.getRunId().equals(inv.getArgument(0)))
                .sorted(Comparator.comparingInt(KnowledgeAnalysisStepRunEntity::getStepOrder))
                .toList());
        when(stepRuns.findByReuseSourceStepRunIdIn(any())).thenAnswer(inv -> stepRunRows.stream()
                .filter(s -> ((java.util.Collection<String>) inv.getArgument(0))
                        .contains(s.getReuseSourceStepRunId()))
                .toList());
        when(stepRuns.saveAll(any())).thenAnswer(inv -> inv.getArgument(0));
        doAnswer(inv -> {
            stepRunRows.removeIf(s -> s.getRunId().equals(inv.getArgument(0)));
            return null;
        }).when(stepRuns).deleteByRunId(anyString());
        doAnswer(inv -> {
            runMap.remove(((KnowledgeAnalysisRunEntity) inv.getArgument(0)).getId());
            return null;
        }).when(runs).delete(any());
        when(revisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(revisionMap.get(inv.getArgument(0))));
        when(revisions.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(gateway.revision(anyString())).thenReturn(null);
        when(revisionDomains.findByRevisionId(anyString())).thenAnswer(inv -> domainRows.stream()
                .filter(d -> d.getRevisionId().equals(inv.getArgument(0))).toList());
        when(revisionContentTypes.findByRevisionId(anyString())).thenAnswer(inv -> contentTypeRows.stream()
                .filter(c -> c.getRevisionId().equals(inv.getArgument(0))).toList());
        when(identityService.currentActor()).thenReturn("alice");

        service = new KnowledgeAnalysisRunService(templates, versions, runs, stepRuns, revisions,
                revisionDomains, revisionContentTypes, templateService, registry, gateway,
                identityService, audit, artifacts, executionService, itemRevisions, batchItems,
                artifactRepo, authorization, mapper);
    }

    @Test
    void recommendPrioritizesContentTypeMatchesThenFiltersIncompatible() {
        template("t_guide", "guide", "指南解析", "[\"TECH\"]", "[\"GUIDE\"]", 1, Instant.parse("2026-12-01T00:00:00Z"));
        template("t_api", "api", "接口解析", "[\"TECH\"]", "[\"GUIDE\",\"API\"]", 1,
                Instant.parse("2026-11-01T00:00:00Z"));
        template("t_faq", "faq", "FAQ 解析", (String) null, "[\"FAQ\"]", 1,
                Instant.parse("2026-12-02T00:00:00Z"));

        List<AnalysisRecommendationView> result = service.recommend(
                List.of("TECH"), List.of("GUIDE", "API"));

        assertThat(result).extracting(AnalysisRecommendationView::templateKey)
                .containsExactly("api", "guide");
        assertThat(result.get(0).contentTypeMatches()).isEqualTo(2);
        assertThat(result.get(0).matchedContentTypes()).containsExactlyInAnyOrder("GUIDE", "API");
        assertThat(result.get(0).businessDomainMatches()).isEqualTo(1);
    }

    @Test
    void recommendWithUnknownContentTypeOnlyOffersGenericTemplates() {
        template("t_guide", "guide", "指南解析", null, "[\"GUIDE\"]", 1, Instant.now());
        template("t_generic", "generic", "通用解析", (String) null, (String) null, 1, Instant.now());

        List<AnalysisRecommendationView> result = service.recommend(List.of(), List.of());

        assertThat(result).extracting(AnalysisRecommendationView::templateKey)
                .containsExactly("generic");
    }

    @Test
    void autoSelectRequiresUniqueBestCandidate() {
        template("t_guide", "guide", "指南解析", null, "[\"GUIDE\"]", 1, Instant.now());
        template("t_guide2", "guide2", "另一指南解析", null, "[\"GUIDE\"]", 1, Instant.now());

        assertThat(service.autoSelect(List.of(), List.of("GUIDE")).isTemplate()).isFalse();

        versionMap.clear();
        template("t_guide", "guide", "指南解析", null, "[\"GUIDE\"]", 1, Instant.now());
        Selection selection = service.autoSelect(List.of(), List.of("GUIDE"));
        assertThat(selection.isTemplate()).isTrue();
        assertThat(selection.template().getTemplateKey()).isEqualTo("guide");
        assertThat(selection.source()).isEqualTo(KnowledgeAnalysisRunEntity.SOURCE_AUTO);
    }

    @Test
    void autoSelectWithoutMatchFallsBackToBasic() {
        template("t_faq", "faq", "FAQ 解析", null, "[\"FAQ\"]", 1, Instant.now());

        Selection selection = service.autoSelect(List.of(), List.of("GUIDE"));

        assertThat(selection.isTemplate()).isFalse();
        assertThat(selection.mode()).isEqualTo(KnowledgeAnalysisRunEntity.MODE_BASIC);
    }

    @Test
    void resolveRejectsDraftAndMismatchedClassification() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, null);
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);

        assertThatThrownBy(() -> service.resolve(version.getId(), List.of("TECH"), List.of("GUIDE"),
                KnowledgeAnalysisRunEntity.SOURCE_MANUAL))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));

        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
        assertThatThrownBy(() -> service.resolve(version.getId(), List.of("TECH"), List.of("FAQ"),
                KnowledgeAnalysisRunEntity.SOURCE_MANUAL))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("内容类型");
        assertThatThrownBy(() -> service.resolve(version.getId(), List.of("OPS"), List.of("GUIDE"),
                KnowledgeAnalysisRunEntity.SOURCE_MANUAL))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("业务领域");
    }

    @Test
    void createRunSnapshotsTemplateVersionAndSteps() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 2, Instant.now());
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        KnowledgeMaterialRevisionEntity revision = revision("rev_1", "GUIDE", "TECH");

        Selection selection = service.resolve(version.getId(), List.of("TECH"), List.of("GUIDE"),
                KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        KnowledgeAnalysisRunEntity run = service.createRun(revision, "sub_1", selection, "alice");

        assertThat(run.getMode()).isEqualTo(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        assertThat(run.getTemplateVersionId()).isEqualTo(version.getId());
        assertThat(run.getTemplateVersion()).isEqualTo(2);
        assertThat(run.getInputRevisionIdsJson()).contains("rev_1");
        assertThat(run.getStatus()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_QUEUED);

        List<KnowledgeAnalysisStepRunEntity> steps = stepRunRows;
        assertThat(steps).hasSize(1);
        KnowledgeAnalysisStepRunEntity step = steps.get(0);
        assertThat(step.getRunId()).isEqualTo(run.getId());
        assertThat(step.getStepKey()).isEqualTo("structure");
        assertThat(step.getPluginId()).isEqualTo("structure-basic");
        assertThat(step.getPluginType()).isEqualTo("MISSING");
        assertThat(step.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
        assertThat(step.getTimeoutSeconds()).isEqualTo(30);
        assertThat(step.getMaxAttempts()).isEqualTo(2);
    }

    @Test
    void createMultiMaterialRunRecordsAllInputsAndUsesPrimaryClassification() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, Instant.now());
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        revision("rev_1", "GUIDE", "TECH");
        revision("rev_2", "GUIDE", "TECH");

        AnalysisRunView view = service.createMultiMaterialRun(List.of("rev_1", "rev_2"), version.getId());

        assertThat(view.revisionId()).isEqualTo("rev_1");
        assertThat(view.inputRevisionIds()).containsExactly("rev_1", "rev_2");
        assertThat(view.selectionSource()).isEqualTo(KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        assertThat(view.status()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        verify(gateway).revision("rev_1");
        verify(gateway).revision("rev_2");
    }

    @Test
    void trialAllowsDraftVersionRunsSynchronouslyAndStaysOutOfHistory() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, null);
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
        version.setPublishedAt(null);
        revision("rev_1", "GUIDE", "TECH");
        when(templateService.diffAgainstCurrent(version.getId())).thenReturn(
                new AnalysisTrialDiffView(null, null, null, false, false, List.of()));

        AnalysisTrialView view = service.trial(version.getId(), List.of("rev_1"));

        assertThat(view.runId()).isNotBlank();
        assertThat(view.templateVersion()).isEqualTo(1);
        assertThat(view.versionStatus()).isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
        assertThat(view.inputRevisionIds()).containsExactly("rev_1");
        assertThat(view.status()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        verify(executionService, times(1)).executeRun(anyString(), isNull());
        verify(executionService, never()).scheduleAfterCommit(anyString());
        // 试跑不进入资料修订的分析历史
        assertThat(service.runs("rev_1")).isEmpty();
        verify(audit, times(1)).record(eq("alice"), eq("analysis-run"), anyString(),
                eq("TRIAL_ANALYSIS"), eq(true), anyString());
    }

    @Test
    void trialRequiresAtLeastOneSampleRevision() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, null);
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();

        assertThatThrownBy(() -> service.trial(version.getId(), List.of()))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("至少需要一份样本资料");
    }

    @Test
    void createMultiMaterialRunRequiresTwoReadableInputs() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, Instant.now());
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        revision("rev_1", "GUIDE", "TECH");
        revision("rev_2", "GUIDE", "TECH");

        assertThatThrownBy(() -> service.createMultiMaterialRun(List.of("rev_1"), version.getId()))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("至少需要两份");

        when(gateway.revision("rev_2")).thenThrow(new DevMindException(ErrorCode.NOT_FOUND,
                "资料修订不存在或无权访问"));
        assertThatThrownBy(() -> service.createMultiMaterialRun(List.of("rev_1", "rev_2"), version.getId()))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(runMap).isEmpty();
    }

    @Test
    void resultAggregatesStepArtifactsAndDeduplicatesGaps() {
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId("aran_1");
        run.setRevisionId("rev_1");
        run.setMaterialId("mat_1");
        run.setTemplateKey("guide");
        run.setTemplateVersion(1);
        run.setInputRevisionIdsJson("[\"rev_1\",\"rev_2\"]");
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
        runMap.put(run.getId(), run);
        KnowledgeAnalysisStepRunEntity s1 = stepRow("asr_1", 1,
                KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        s1.setArtifactId("art_1");
        KnowledgeAnalysisStepRunEntity s2 = stepRow("asr_2", 2,
                KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        s2.setArtifactId("art_2");
        when(artifacts.stepArtifact("asr_1")).thenReturn(Optional.of(artifact("""
                {"summary":"摘要一","classification":{"businessDomains":["OPS"],"contentTypes":[]},
                 "candidates":[{"title":"A","conclusion":"a","evidence":[]}],
                 "differences":[{"type":"VERSION","description":"v1 与 v2 参数不同"}],
                 "evidenceGaps":["缺版本号"],"pendingReview":["待核实版本"]}""")));
        when(artifacts.stepArtifact("asr_2")).thenReturn(Optional.of(artifact("""
                {"candidates":[{"title":"B","conclusion":"b","evidence":[]}],
                 "conflicts":[{"description":"同条件下参数冲突"}],
                 "evidenceGaps":["缺版本号","缺证"]}""")));

        var result = service.result("aran_1");

        assertThat(result.inputRevisionIds()).containsExactly("rev_1", "rev_2");
        assertThat(result.summary()).isEqualTo("摘要一");
        assertThat(result.classification()).containsEntry("businessDomains", List.of("OPS"));
        assertThat(result.candidates()).extracting(m -> m.get("title"))
                .containsExactly("A", "B");
        assertThat(result.differences()).hasSize(1);
        assertThat(result.conflicts()).hasSize(1);
        assertThat(result.evidenceGaps()).containsExactly("缺版本号", "缺证");
        assertThat(result.pendingReview()).containsExactly("待核实版本");
        assertThat(result.steps()).hasSize(2);
        verify(gateway).revision("rev_1");
        verify(gateway).revision("rev_2");
    }

    private static KnowledgeArtifactEntity artifact(String body) {
        KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
        artifact.setBody(body);
        return artifact;
    }

    @Test
    void reselectCreatesNewRunAndKeepsHistory() {
        templateWithScopes("t_guide", "guide", "指南解析", List.of("TECH"), List.of("GUIDE"), 1, Instant.now());
        KnowledgeAnalysisTemplateVersionEntity version = versionMap.values().iterator().next();
        KnowledgeMaterialRevisionEntity revision = revision("rev_1", "GUIDE", "TECH");
        revision.setAnalysisMode(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        revision.setAnalysisTemplateVersionId(version.getId());
        revision.setAnalysisRunId("aran_old");

        AnalysisRunView view = service.reselect("rev_1", version.getId());

        assertThat(view.id()).isNotEqualTo("aran_old");
        assertThat(view.selectionSource()).isEqualTo(KnowledgeAnalysisRunEntity.SOURCE_RESELECT);
        assertThat(runMap).hasSize(1);
        assertThat(revision.getAnalysisRunId()).isEqualTo(view.id());
        assertThat(revision.getAnalysisMode()).isEqualTo(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        verify(audit, times(1)).record(eq("alice"), eq("material-revision"), eq("rev_1"),
                eq("RESELECT_ANALYSIS"), eq(true), anyString());
    }

    @Test
    void retryResetsUnfinishedStepsAndDispatches() {
        KnowledgeMaterialRevisionEntity revision = revision("rev_1", "GUIDE", "TECH");
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId("aran_1");
        run.setRevisionId(revision.getId());
        run.setMaterialId("mat_1");
        run.setMode(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        run.setTemplateKey("guide");
        run.setSelectionSource(KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_FAILED);
        run.setError("boom");
        run.setStartedAt(Instant.now());
        run.setFinishedAt(Instant.now());
        runMap.put(run.getId(), run);
        KnowledgeAnalysisStepRunEntity done = stepRow("asr_1", 1,
                KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        done.setArtifactId("art_1");
        KnowledgeAnalysisStepRunEntity failed = stepRow("asr_2", 2,
                KnowledgeAnalysisStepRunEntity.STATUS_FAILED);
        failed.setAttempts(2);
        failed.setError("step boom");
        failed.setStartedAt(Instant.now());
        failed.setFinishedAt(Instant.now());
        KnowledgeAnalysisStepRunEntity skipped = stepRow("asr_3", 3,
                KnowledgeAnalysisStepRunEntity.STATUS_SKIPPED);
        skipped.setError("前序步骤失败");

        AnalysisRunView view = service.retry("aran_1");

        assertThat(view.status()).isEqualTo(KnowledgeAnalysisRunEntity.STATUS_QUEUED);
        assertThat(done.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        assertThat(done.getArtifactId()).isEqualTo("art_1");
        assertThat(failed.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
        assertThat(failed.getAttempts()).isEqualTo(2);
        assertThat(failed.getError()).isNull();
        assertThat(failed.getStartedAt()).isNull();
        assertThat(skipped.getStatus()).isEqualTo(KnowledgeAnalysisStepRunEntity.STATUS_PENDING);
        assertThat(skipped.getError()).isNull();
        assertThat(run.getError()).isNull();
        assertThat(run.getStartedAt()).isNull();
        verify(executionService, times(1)).scheduleAfterCommit("aran_1");
        verify(audit, times(1)).record(eq("alice"), eq("analysis-run"), eq("aran_1"),
                eq("RETRY_ANALYSIS"), eq(true), anyString());
    }

    @Test
    void retryRejectsRunningOrSucceededRuns() {
        KnowledgeMaterialRevisionEntity revision = revision("rev_1", "GUIDE", "TECH");
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId("aran_1");
        run.setRevisionId(revision.getId());
        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_RUNNING);
        runMap.put(run.getId(), run);

        assertThatThrownBy(() -> service.retry("aran_1"))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));

        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED);
        assertThatThrownBy(() -> service.retry("aran_1"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("无需重试");
    }

    @Test
    void basicSelectionClearsTemplatePointers() {
        KnowledgeMaterialRevisionEntity revision = revision("rev_1", "GUIDE", "TECH");
        revision.setAnalysisMode(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        revision.setAnalysisTemplateId("t_guide");
        revision.setAnalysisTemplateKey("guide");
        revision.setAnalysisTemplateVersion(1);
        revision.setAnalysisTemplateVersionId("atv_1");
        revision.setAnalysisRunId("aran_1");
        KnowledgeSubmissionEntity submission = new KnowledgeSubmissionEntity();

        service.recordSelection(revision, submission,
                Selection.basic(KnowledgeAnalysisRunEntity.SOURCE_MANUAL), null);

        assertThat(revision.getAnalysisMode()).isEqualTo(KnowledgeAnalysisRunEntity.MODE_BASIC);
        assertThat(revision.getAnalysisTemplateId()).isNull();
        assertThat(revision.getAnalysisTemplateKey()).isNull();
        assertThat(revision.getAnalysisTemplateVersion()).isNull();
        assertThat(revision.getAnalysisTemplateVersionId()).isNull();
        assertThat(revision.getAnalysisRunId()).isNull();
        assertThat(submission.getAnalysisMode()).isEqualTo(KnowledgeAnalysisRunEntity.MODE_BASIC);
        assertThat(submission.getAnalysisRunId()).isNull();
    }

    // ---------------- 删除（FR-23） ----------------

    @Test
    void creatorDeletesTerminalRunCascadingStepsAndArtifacts() {
        newRun("aran_1", KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED, "alice");
        stepRow("asr_1", 1, KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);

        service.deleteRun("aran_1");

        assertThat(runMap).isEmpty();
        assertThat(stepRunRows).isEmpty();
        verify(artifactRepo).deleteByStepRunIdIn(List.of("asr_1"));
        verify(audit).record(eq("alice"), eq("analysis-run"), eq("aran_1"),
                eq("DELETE"), eq(true), anyString());
    }

    @Test
    void deleteRunRejectsNonTerminalRun() {
        KnowledgeAnalysisRunEntity run = newRun("aran_1",
                KnowledgeAnalysisRunEntity.STATUS_QUEUED, "alice");
        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));

        run.setStatus(KnowledgeAnalysisRunEntity.STATUS_RUNNING);
        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("排队或执行");
        assertThat(runMap).hasSize(1);
    }

    @Test
    void deleteRunBlockedByFlowbackBatchAndCurrentPointerReferences() {
        newRun("aran_1", KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED, "alice");

        when(itemRevisions.existsByUpstreamAnalysisRunId("aran_1")).thenReturn(true);
        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("回流知识草稿");
        when(itemRevisions.existsByUpstreamAnalysisRunId("aran_1")).thenReturn(false);

        when(batchItems.existsByRunId("aran_1")).thenReturn(true);
        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("批次台账");
        when(batchItems.existsByRunId("aran_1")).thenReturn(false);

        when(revisions.existsByAnalysisRunId("aran_1")).thenReturn(true);
        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT))
                .hasMessageContaining("选链");
        assertThat(runMap).hasSize(1);
    }

    @Test
    void deleteRunByNonCreatorWithoutManageGrantIsNotFound() {
        newRun("aran_1", KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED, "bob");
        when(authorization.canManageAnalysis()).thenReturn(false);

        assertThatThrownBy(() -> service.deleteRun("aran_1"))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.NOT_FOUND));
        verify(audit).record(eq("alice"), eq("analysis-run"), eq("aran_1"),
                eq("DELETE"), eq(false), eq("ACL_DENY"));
        assertThat(runMap).hasSize(1);
    }

    @Test
    void manageAnalysisHolderDeletesOthersTerminalRun() {
        newRun("aran_1", KnowledgeAnalysisRunEntity.STATUS_FAILED, "bob");
        when(authorization.canManageAnalysis()).thenReturn(true);

        service.deleteRun("aran_1");

        assertThat(runMap).isEmpty();
    }

    @Test
    void deleteRunNullsReuseSourceReferencesFromOtherRuns() {
        newRun("aran_1", KnowledgeAnalysisRunEntity.STATUS_SUCCEEDED, "alice");
        stepRow("asr_1", 1, KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        // 其他运行的步骤复用了被删步骤的产物：置空降级
        KnowledgeAnalysisStepRunEntity other = stepRow("asr_2", 2,
                KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        other.setRunId("aran_other");
        other.setReuseSourceStepRunId("asr_1");
        // 同一运行内的复用引用随步骤删除，无需置空
        KnowledgeAnalysisStepRunEntity same = stepRow("asr_3", 3,
                KnowledgeAnalysisStepRunEntity.STATUS_SUCCEEDED);
        same.setReuseSourceStepRunId("asr_1");

        service.deleteRun("aran_1");

        assertThat(other.getReuseSourceStepRunId()).isNull();
        verify(stepRuns).saveAll(List.of(other));
        assertThat(runMap).isEmpty();
        assertThat(stepRunRows).containsExactly(other);
    }

    // ---------------- 工具 ----------------

    private KnowledgeAnalysisRunEntity newRun(String id, String status, String createdBy) {
        KnowledgeAnalysisRunEntity run = new KnowledgeAnalysisRunEntity();
        run.setId(id);
        run.setRevisionId("rev_1");
        run.setMaterialId("mat_1");
        run.setMode(KnowledgeAnalysisRunEntity.MODE_TEMPLATE);
        run.setTemplateKey("guide");
        run.setTemplateVersion(1);
        run.setStatus(status);
        run.setCreatedBy(createdBy);
        run.setCreatedAt(Instant.now());
        runMap.put(id, run);
        return run;
    }

    private KnowledgeAnalysisStepRunEntity stepRow(String id, int order, String status) {
        KnowledgeAnalysisStepRunEntity step = new KnowledgeAnalysisStepRunEntity();
        step.setId(id);
        step.setRunId("aran_1");
        step.setStepKey(id);
        step.setName(id);
        step.setStepOrder(order);
        step.setPluginId("structure-basic");
        step.setPluginVersion("1");
        step.setStatus(status);
        stepRunRows.add(step);
        return step;
    }

    private KnowledgeMaterialRevisionEntity revision(String id, String contentType, String domain) {
        KnowledgeMaterialRevisionEntity revision = new KnowledgeMaterialRevisionEntity();
        revision.setId(id);
        revision.setMaterialId("mat_1");
        revision.setRevisionNo(1);
        revisionMap.put(id, revision);
        domainRows.add(new KnowledgeRevisionDomainEntity(id, domain,
                KnowledgeRevisionDomainEntity.SOURCE_ORIGINAL, true));
        contentTypeRows.add(new KnowledgeRevisionContentTypeEntity(id, contentType,
                KnowledgeRevisionDomainEntity.SOURCE_ORIGINAL, true));
        return revision;
    }

    private void templateWithScopes(String id, String key, String name, List<String> domains,
                                    List<String> types, int versionNo, Instant publishedAt) {
        template(id, key, name, write(domains), write(types), versionNo, publishedAt);
    }

    private void template(String id, String key, String name, String domainsJson,
                          String typesJson, int versionNo, Instant publishedAt) {
        KnowledgeAnalysisTemplateEntity template = new KnowledgeAnalysisTemplateEntity();
        template.setId(id);
        template.setTemplateKey(key);
        template.setName(name);
        templateMap.put(id, template);

        KnowledgeAnalysisTemplateVersionEntity version = new KnowledgeAnalysisTemplateVersionEntity();
        version.setId("atv_" + id + "_" + versionNo);
        version.setTemplateId(id);
        version.setTemplateKey(key);
        version.setVersion(versionNo);
        version.setBusinessDomainsJson(domainsJson);
        version.setContentTypesJson(typesJson);
        version.setStatus(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
        version.setPublishedAt(publishedAt);
        versionMap.put(version.getId(), version);
    }

    private String write(List<String> values) {
        return values == null ? null : mapper.writeValueAsString(values);
    }

    private static StepDefinition step() {
        return new StepDefinition("structure", "结构解析", 1, "structure-basic", "1",
                Map.of("maxSections", "100"), true, 30, 2, null, null);
    }
}
