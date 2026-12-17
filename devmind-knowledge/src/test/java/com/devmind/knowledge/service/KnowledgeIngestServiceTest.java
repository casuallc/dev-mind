package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.attachment.AttachmentStore;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeIngestAnomalyEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
import com.devmind.knowledge.parser.KnowledgeParserRegistry;
import com.devmind.knowledge.parser.MarkdownParser;
import com.devmind.knowledge.parser.PlainTextParser;
import com.devmind.knowledge.repo.KnowledgeAnalysisRunRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisStepRunRepository;
import com.devmind.knowledge.repo.KnowledgeArtifactRepository;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeIngestAnomalyRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialGrantRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionDomainRepository;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import com.devmind.knowledge.repo.KnowledgeSubmissionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-01/FR-02/FR-08：接收网关的幂等、源修订去重、冲突异常、断点重试与文件托管。
 * 仓储用内存 Map + Mockito 桩（全仓无 @SpringBootTest）；解析走真实 ArtifactService/解析器。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeIngestServiceTest {

    @Mock KnowledgeSourceInstanceRepository sources;
    @Mock KnowledgeSubmissionRepository submissions;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeMaterialRevisionRepository revisions;
    @Mock KnowledgeRevisionDomainRepository revisionDomains;
    @Mock KnowledgeRevisionContentTypeRepository revisionContentTypes;
    @Mock KnowledgeBusinessDomainRepository domains;
    @Mock KnowledgeContentTypeRepository contentTypes;
    @Mock KnowledgeIngestAnomalyRepository anomalies;
    @Mock KnowledgeArtifactRepository artifactRepo;
    @Mock KnowledgeMaterialGrantRepository grants;
    @Mock KnowledgeAnalysisRunRepository analysisRunRepo;
    @Mock KnowledgeAnalysisStepRunRepository stepRunRepo;
    @Mock KnowledgeAuthorizationService authorization;
    @Mock ObjectProvider<AttachmentStore> attachmentProvider;
    @Mock AttachmentStore attachmentStore;
    @Mock IdentityService identityService;
    @Mock KnowledgeAuditService audit;
    @Mock KnowledgeAnalysisRunService analysisRuns;

    private final KnowledgeProperties props = new KnowledgeProperties();
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Map<String, KnowledgeSubmissionEntity> submissionMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeMaterialEntity> materialMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeMaterialRevisionEntity> revisionMap = new LinkedHashMap<>();
    private final Map<String, KnowledgeArtifactEntity> artifactMap = new LinkedHashMap<>();
    private final List<KnowledgeRevisionDomainEntity> domainRows = new ArrayList<>();
    private final List<KnowledgeRevisionContentTypeEntity> contentTypeRows = new ArrayList<>();
    private final List<KnowledgeIngestAnomalyEntity> anomalyRows = new ArrayList<>();
    private final AtomicLong anomalySeq = new AtomicLong();

    private KnowledgeIngestService service;

    @BeforeEach
    void setUp() {
        KnowledgeSourceInstanceEntity manual = new KnowledgeSourceInstanceEntity();
        manual.setId(KnowledgeSourceInstanceEntity.MANUAL_ID);
        manual.setPluginId("manual");
        manual.setPluginVersion("1");
        manual.setName("手工提交");
        manual.setStatus(KnowledgeSourceInstanceEntity.STATUS_ACTIVE);
        manual.setConfigJson("{}");
        when(sources.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable("manual".equals(inv.getArgument(0)) ? manual : null));

        when(submissions.findBySourceInstanceIdAndSubmissionKey(anyString(), anyString()))
                .thenAnswer(inv -> Optional.ofNullable(submissionMap.get(
                        inv.getArgument(0) + "|" + inv.getArgument(1))));
        when(submissions.save(any())).thenAnswer(inv -> {
            KnowledgeSubmissionEntity s = inv.getArgument(0);
            submissionMap.put(s.getSourceInstanceId() + "|" + s.getSubmissionKey(), s);
            return s;
        });

        when(materials.save(any())).thenAnswer(inv -> {
            KnowledgeMaterialEntity m = inv.getArgument(0);
            materialMap.put(m.getId(), m);
            return m;
        });
        when(materials.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(materialMap.get(inv.getArgument(0))));
        when(materials.findBySourceInstanceIdAndSourceRecordId(anyString(), anyString()))
                .thenAnswer(inv -> materialMap.values().stream()
                        .filter(m -> m.getSourceInstanceId().equals(inv.getArgument(0))
                                && m.getSourceRecordId().equals(inv.getArgument(1)))
                        .findFirst());

        when(revisions.save(any())).thenAnswer(inv -> {
            KnowledgeMaterialRevisionEntity r = inv.getArgument(0);
            revisionMap.put(r.getId(), r);
            return r;
        });
        when(revisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(revisionMap.get(inv.getArgument(0))));
        when(revisions.findByMaterialIdAndSourceRevision(anyString(), anyString()))
                .thenAnswer(inv -> revisionMap.values().stream()
                        .filter(r -> r.getMaterialId().equals(inv.getArgument(0))
                                && inv.getArgument(1).equals(r.getSourceRevision()))
                        .findFirst());
        when(revisions.findFirstByMaterialIdOrderByRevisionNoDesc(anyString()))
                .thenAnswer(inv -> revisionMap.values().stream()
                        .filter(r -> r.getMaterialId().equals(inv.getArgument(0)))
                        .max(Comparator.comparingInt(KnowledgeMaterialRevisionEntity::getRevisionNo)));
        when(revisions.findByMaterialIdOrderByRevisionNoDesc(anyString()))
                .thenAnswer(inv -> revisionMap.values().stream()
                        .filter(r -> r.getMaterialId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparingInt(KnowledgeMaterialRevisionEntity::getRevisionNo).reversed())
                        .toList());

        when(revisionDomains.save(any())).thenAnswer(inv -> {
            KnowledgeRevisionDomainEntity d = inv.getArgument(0);
            domainRows.add(d);
            return d;
        });
        when(revisionDomains.findByRevisionId(anyString())).thenAnswer(inv -> domainRows.stream()
                .filter(d -> d.getRevisionId().equals(inv.getArgument(0))).toList());
        when(revisionContentTypes.save(any())).thenAnswer(inv -> {
            KnowledgeRevisionContentTypeEntity c = inv.getArgument(0);
            contentTypeRows.add(c);
            return c;
        });
        when(revisionContentTypes.findByRevisionId(anyString())).thenAnswer(inv -> contentTypeRows.stream()
                .filter(c -> c.getRevisionId().equals(inv.getArgument(0))).toList());

        KnowledgeBusinessDomainEntity tech = new KnowledgeBusinessDomainEntity("TECH", "基础技术知识", 3);
        when(domains.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable("TECH".equals(inv.getArgument(0)) ? tech : null));
        KnowledgeContentTypeEntity guide = new KnowledgeContentTypeEntity("GUIDE", "操作指南类", 2);
        when(contentTypes.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable("GUIDE".equals(inv.getArgument(0)) ? guide : null));

        when(anomalies.save(any())).thenAnswer(inv -> {
            KnowledgeIngestAnomalyEntity a = inv.getArgument(0);
            a.setId(anomalySeq.incrementAndGet());
            anomalyRows.add(a);
            return a;
        });

        when(artifactRepo.save(any())).thenAnswer(inv -> {
            KnowledgeArtifactEntity a = inv.getArgument(0);
            artifactMap.put(a.getId(), a);
            return a;
        });
        when(artifactRepo.findByRevisionIdOrderByCreatedAtDesc(anyString()))
                .thenAnswer(inv -> artifactMap.values().stream()
                        .filter(a -> a.getRevisionId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparing(KnowledgeArtifactEntity::getCreatedAt,
                                Comparator.nullsFirst(Comparator.naturalOrder())).reversed())
                        .toList());

        when(identityService.currentActor()).thenReturn("alice");
        when(authorization.canManageMaterial(any())).thenAnswer(inv ->
                identityService.currentActor().equals(
                        inv.<KnowledgeMaterialEntity>getArgument(0).getMaintainer()));
        when(attachmentProvider.getIfAvailable()).thenReturn(attachmentStore);
        when(attachmentStore.storeManaged(any(), anyLong(), any(), any(), any(), any(), any(),
                eq(KnowledgeAttachmentGuard.ID))).thenReturn("att_1");

        MarkdownParser markdown = new MarkdownParser();
        KnowledgeParserRegistry registry = new KnowledgeParserRegistry(
                List.of(markdown, new PlainTextParser(markdown)), props);
        KnowledgeArtifactService artifactService =
                new KnowledgeArtifactService(artifactRepo, revisions, registry, mapper);
        service = buildService(artifactService);
    }

    private KnowledgeIngestService buildService(KnowledgeArtifactService artifactService) {
        return new KnowledgeIngestService(sources, submissions, materials, revisions, revisionDomains,
                revisionContentTypes, domains, contentTypes, anomalies, grants, artifactRepo,
                analysisRunRepo, stepRunRepo, authorization, artifactService,
                analysisRuns, identityService, audit, attachmentProvider, props, mapper);
    }

    @Test
    void acquiresLowerLockStripeBeforeHigherStripe() throws Exception {
        // sub:manual:key31 hashes to stripe 3 and mat:manual:rec8 hashes to stripe 2.
        Object[] locks = (Object[]) ReflectionTestUtils.getField(service, "locks");
        FutureTask<ReceiptView> submission = new FutureTask<>(
                () -> service.submit(text("key31", "# A", "rec8", null)));
        Thread worker = new Thread(submission, "knowledge-lock-order");
        synchronized (locks[2]) {
            worker.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (worker.getState() != Thread.State.BLOCKED && !submission.isDone()
                    && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            var info = ManagementFactory.getThreadMXBean()
                    .getThreadInfo(new long[]{worker.threadId()}, true, false)[0];
            assertThat(info).isNotNull();
            assertThat(info.getLockInfo().getIdentityHashCode())
                    .isEqualTo(System.identityHashCode(locks[2]));
            assertThat(info.getLockedMonitors())
                    .noneMatch(m -> m.getIdentityHashCode() == System.identityHashCode(locks[3]));
        }
        assertThat(submission.get(5, TimeUnit.SECONDS).revisionId()).isNotBlank();
    }

    @Test
    void contributorCannotAppendToAnotherUsersMaterial() {
        service.submit(text("k1", "# Original", "R1", "v1"));
        when(identityService.currentActor()).thenReturn("bob");

        assertThatThrownBy(() -> service.submit(text("k2", "# Other", "R1", "v2")))
                .isInstanceOfSatisfying(DevMindException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(revisionMap).hasSize(1);
        assertThat(submissionMap).hasSize(1);
    }

    @Test
    void contributorCannotSubmitIntoManagedSourceButSyncCan() {
        var source = new KnowledgeSourceInstanceEntity();
        source.setId("managed");
        source.setPluginId("link");
        source.setMaintainer("owner");
        when(sources.findById("managed")).thenReturn(Optional.of(source));
        IngestCommand command = new IngestCommand("1", "link", "managed", "k1", "R1", "v1",
                "标题", "MD", "# A", null, null, null, null, null, null, null,
                List.of(), List.of(), null, null, null, null, null, null, "owner", null);

        assertThatThrownBy(() -> service.submit(command))
                .isInstanceOfSatisfying(DevMindException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        assertThat(service.submitAs(command, "owner").revisionId()).isNotBlank();
    }

    @Test
    void syncReusesConsecutiveContentButRegistersReturnToEarlierContent() {
        ReceiptView first = service.submitAs(text("run1", "# A", "R1", null), "alice");
        ReceiptView unchanged = service.submitAs(text("run2", "# A", "R1", null), "alice");
        service.submitAs(text("run3", "# B", "R1", null), "alice");
        IngestCommand returning = text("run4", "# A", "R1", null);
        ReceiptView third = service.submitAs(returning, "alice");

        assertThat(unchanged.replay()).isTrue();
        assertThat(unchanged.revisionId()).isEqualTo(first.revisionId());
        assertThat(third.replay()).isFalse();
        assertThat(third.revisionId()).isNotEqualTo(first.revisionId());
        assertThat(service.submitAs(returning, "alice").revisionId()).isEqualTo(third.revisionId());
        assertThat(revisionMap).hasSize(3);
    }

    @Test
    void firstSubmissionRegistersRevisionAndParses() {
        ReceiptView receipt = service.submit(text("k1", "# 标题\n正文", "R1", null));

        assertThat(receipt.status()).isEqualTo(KnowledgeSubmissionEntity.STATUS_REGISTERED);
        assertThat(receipt.replay()).isFalse();
        assertThat(receipt.revisionNo()).isEqualTo(1);
        assertThat(receipt.parseStatus()).isEqualTo(KnowledgeMaterialRevisionEntity.PARSE_PARSED);
        assertThat(domainRows).hasSize(1);
        assertThat(contentTypeRows).hasSize(1);
        assertThat(artifactMap).hasSize(1);
        verify(attachmentStore, never()).storeManaged(any(), anyLong(), any(), any(), any(), any(), any(),
                anyString());
    }

    @Test
    void sameKeySameRequestReturnsReplayReceipt() {
        IngestCommand command = text("k1", "# 标题\n正文", "R1", null);
        ReceiptView first = service.submit(command);
        ReceiptView second = service.submit(command);

        assertThat(second.replay()).isTrue();
        assertThat(second.revisionId()).isEqualTo(first.revisionId());
        assertThat(revisionMap).hasSize(1);
        assertThat(artifactMap).hasSize(1);
    }

    @Test
    void sameKeyDifferentRequestConflicts() {
        service.submit(text("k1", "# A", "R1", null));

        assertThatThrownBy(() -> service.submit(text("k1", "# B", "R1", null)))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void sameContentWithoutSourceRevisionReusesLatestRevision() {
        ReceiptView first = service.submit(text("k1", "# A", "R1", null));
        ReceiptView second = service.submit(text("k2", "# A", "R1", null));

        assertThat(second.revisionId()).isEqualTo(first.revisionId());
        assertThat(second.revisionNo()).isEqualTo(1);
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void changedContentWithoutSourceRevisionAppendsRevision() {
        ReceiptView first = service.submit(text("k1", "# A", "R1", null));
        ReceiptView second = service.submit(text("k2", "# B", "R1", null));

        assertThat(second.revisionNo()).isEqualTo(2);
        assertThat(second.revisionId()).isNotEqualTo(first.revisionId());
        assertThat(revisionMap).hasSize(2);
    }

    @Test
    void changedBackToOldContentStillAppendsRevision() {
        ReceiptView first = service.submit(text("k1", "# A", "R1", null));
        service.submit(text("k2", "# B", "R1", null));
        ReceiptView third = service.submit(text("k3", "# A", "R1", null));

        assertThat(third.revisionNo()).isEqualTo(3);
        assertThat(third.revisionId()).isNotEqualTo(first.revisionId());
    }

    @Test
    void sameSourceRevisionSameDigestReusesWithoutNewRevision() {
        ReceiptView first = service.submit(text("k1", "# A", "R1", "v1"));
        ReceiptView second = service.submit(text("k2", "# A", "R1", "v1"));

        assertThat(second.revisionId()).isEqualTo(first.revisionId());
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void sameSourceRevisionDifferentDigestRecordsAnomalyAndConflicts() {
        service.submit(text("k1", "# A", "R1", "v1"));

        assertThatThrownBy(() -> service.submit(text("k2", "# B", "R1", "v1")))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));
        assertThat(anomalyRows).hasSize(1);
        assertThat(anomalyRows.get(0).getStatus()).isEqualTo(KnowledgeIngestAnomalyEntity.STATUS_OPEN);
        KnowledgeSubmissionEntity conflicted = submissionMap.get("manual|k2");
        assertThat(conflicted.getStatus()).isEqualTo(KnowledgeSubmissionEntity.STATUS_ANOMALY);
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void parseFailureLeavesSubmissionRejectedAndRetryCompletes() {
        KnowledgeArtifactService flaky = mock(KnowledgeArtifactService.class);
        when(flaky.latest(anyString())).thenReturn(Optional.empty());
        KnowledgeArtifactEntity ok = new KnowledgeArtifactEntity();
        ok.setId("art_ok");
        ok.setStatus(KnowledgeArtifactEntity.STATUS_SUCCEEDED);
        when(flaky.parse(any(), any()))
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(ok);
        KnowledgeIngestService failing = buildService(flaky);
        IngestCommand command = text("k1", "# A", "R1", null);

        assertThatThrownBy(() -> failing.submit(command))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.INTERNAL));
        assertThat(submissionMap.get("manual|k1").getStatus())
                .isEqualTo(KnowledgeSubmissionEntity.STATUS_REJECTED);

        ReceiptView retried = failing.submit(command);
        assertThat(retried.status()).isEqualTo(KnowledgeSubmissionEntity.STATUS_REGISTERED);
        assertThat(retried.replay()).isFalse();
        verify(flaky, times(2)).parse(any(), any());
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void fileSubmissionStoresManagedOriginalThenParses() {
        IngestCommand command = file("k1", "指南.md", "# 指南\n正文", "R1", null);

        ReceiptView receipt = service.submit(command);

        assertThat(receipt.status()).isEqualTo(KnowledgeSubmissionEntity.STATUS_REGISTERED);
        verify(attachmentStore).storeManaged(any(), anyLong(), eq("指南.md"), any(), eq("alice"),
                any(), eq("文件资料"), eq(KnowledgeAttachmentGuard.ID));
        KnowledgeMaterialRevisionEntity revision = revisionMap.values().iterator().next();
        assertThat(revision.getAttachmentId()).isEqualTo("att_1");
        assertThat(revision.getFormat()).isEqualTo("MD");
    }

    @Test
    void mismatchedFileContentIsRejectedBeforeStorage() {
        IngestCommand command = file("k1", "伪.pdf", "not a pdf", "R1", null);

        assertThatThrownBy(() -> service.submit(command))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));
        verify(attachmentStore, never()).storeManaged(any(), anyLong(), any(), any(), any(), any(), any(),
                anyString());
        assertThat(submissionMap).isEmpty();
    }

    @Test
    void missingClassificationsMarkBothDimensionsPending() {
        IngestCommand command = new IngestCommand("1.0", "MANUAL", "manual", "k1", "R1", null,
                "无分类资料", "TXT", "纯文本内容", null, null, null, null, null, null, null,
                List.of(), List.of(), null, null, "PRIVATE", "RESTRICTED", null, null, "alice", null);

        ReceiptView receipt = service.submit(command);

        KnowledgeMaterialRevisionEntity revision = revisionMap.get(receipt.revisionId());
        assertThat(revision.isBusinessDomainPending()).isTrue();
        assertThat(revision.isContentTypePending()).isTrue();
        assertThat(domainRows).isEmpty();
        assertThat(contentTypeRows).isEmpty();
    }

    @Test
    void unknownClassificationCodeIsRejected() {
        IngestCommand command = new IngestCommand("1.0", "MANUAL", "manual", "k1", "R1", null,
                "未知分类", "TXT", "内容", null, null, null, null, null, null, null,
                List.of("NOPE"), List.of("GUIDE"), null, null, "PRIVATE", "RESTRICTED", null, null, "alice", null);

        assertThatThrownBy(() -> service.submit(command))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));
    }

    @Test
    void projectAccessRequiresProjectId() {
        IngestCommand command = new IngestCommand("1.0", "MANUAL", "manual", "k1", "R1", null,
                "项目资料", "TXT", "内容", null, null, null, null, null, null, null,
                List.of(), List.of(), null, null, "PROJECT", "RESTRICTED", null, null, "alice", null);

        assertThatThrownBy(() -> service.submit(command))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.BAD_REQUEST));
    }

    @Test
    void deleteMaterialRunsInsideTransaction() throws Exception {
        // 派生 deleteBy 是「先查再删」，无事务时 Spring Data 抛
        // "No EntityManager with actual transaction available"（500）；钉死 deleteMaterial 必须事务包裹。
        assertThat(KnowledgeIngestService.class.getMethod("deleteMaterial", String.class)
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class))
                .isNotNull();
    }

    @Test
    void deleteMaterialCascadesAndAudits() {
        ReceiptView receipt = service.submit(text("k1", "# 标题\n正文", "R1", null));
        doReturn(true).when(authorization).canManageMaterial(any());

        service.deleteMaterial(receipt.materialId());

        verify(grants).deleteByMaterialId(receipt.materialId());
        verify(submissions).deleteByMaterialId(receipt.materialId());
        verify(artifactRepo).deleteByRevisionId(receipt.revisionId());
        verify(revisionDomains).deleteByRevisionId(receipt.revisionId());
        verify(revisionContentTypes).deleteByRevisionId(receipt.revisionId());
        verify(revisions).deleteAll(any());
        verify(materials).delete(any());
        verify(audit).record(eq("alice"), eq("material"), eq(receipt.materialId()), eq("DELETE"),
                eq(true), any());
    }

    @Test
    void deleteMaterialBlockedWhenAnalysisRunActive() {
        ReceiptView receipt = service.submit(text("k1", "# 标题\n正文", "R1", null));
        doReturn(true).when(authorization).canManageMaterial(any());
        KnowledgeAnalysisRunEntity running = new KnowledgeAnalysisRunEntity();
        running.setId("run_1");
        running.setStatus(KnowledgeAnalysisRunEntity.STATUS_RUNNING);
        when(analysisRunRepo.findByMaterialIdOrderByCreatedAtDesc(receipt.materialId()))
                .thenReturn(List.of(running));

        assertThatThrownBy(() -> service.deleteMaterial(receipt.materialId()))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.CONFLICT));
        verify(materials, never()).delete(any());
    }

    @Test
    void deleteMaterialDeniedForUnauthorized() {
        ReceiptView receipt = service.submit(text("k1", "# 标题\n正文", "R1", null));
        doReturn(false).when(authorization).canManageMaterial(any());

        assertThatThrownBy(() -> service.deleteMaterial(receipt.materialId()))
                .isInstanceOf(DevMindException.class)
                .satisfies(e -> assertThat(((DevMindException) e).getErrorCode())
                        .isEqualTo(ErrorCode.NOT_FOUND));
        verify(audit).record(eq("alice"), eq("material"), eq(receipt.materialId()), eq("DELETE"),
                eq(false), eq("ACL_DENY"));
        verify(materials, never()).delete(any());
    }

    private static IngestCommand text(String submissionKey, String content, String recordId, String sourceRev) {
        return new IngestCommand("1.0", "MANUAL", "manual", submissionKey, recordId, sourceRev,
                "文本资料", "MD", content, null, null, null, null, null, null, null,
                List.of("TECH"), List.of("GUIDE"), null, List.of("标签"), "PRIVATE", "RESTRICTED",
                null, null, "alice", null);
    }

    private static IngestCommand file(String submissionKey, String name, String content,
                                      String recordId, String sourceRev) {
        return new IngestCommand("1.0", "MANUAL", "manual", submissionKey, recordId, sourceRev,
                "文件资料", null, null, content.getBytes(StandardCharsets.UTF_8), name,
                "text/markdown", null, null, null, null, List.of("TECH"), List.of("GUIDE"), null,
                List.of("标签"), "PRIVATE", "RESTRICTED", null, null, "alice", null);
    }
}
