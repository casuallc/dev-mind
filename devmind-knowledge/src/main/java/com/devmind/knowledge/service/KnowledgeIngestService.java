package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.attachment.AttachmentStore;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.model.KnowledgeAnalysisRunEntity;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeIngestAnomalyEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * CAP-119 FR-01/FR-02/FR-08 统一接收网关（M0 手工提交）。
 *
 * <p>可靠接收顺序：接收记录 RECEIVED → 原件托管落盘（文件）→ 资料/资料修订登记 →
 * 解析产物 → 接收记录 REGISTERED → 返回回执。任一步失败：补偿删除本次孤儿原件并把
 * 接收记录置 REJECTED（可同键重试）；同一源修订号异内容则记异常，不覆盖原修订。</p>
 *
 * <p>幂等：{@code (sourceInstanceId, submissionKey)} 唯一，请求指纹相同返回原回执，
 * 不同报 409。无源修订号时按内容摘要串行比较当前修订，允许 A→B→A。</p>
 */
@Service
public class KnowledgeIngestService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestService.class);
    private static final DateTimeFormatter GLOBAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String MANAGED_BY = "knowledge";
    private static final Set<String> SENSITIVITY = Set.of("NORMAL", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");
    private static final Set<String> VALUE_SOURCES = Set.of(
            KnowledgeRevisionDomainEntity.SOURCE_ORIGINAL,
            KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED,
            KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED);

    private final KnowledgeSourceInstanceRepository sources;
    private final KnowledgeSubmissionRepository submissions;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeRevisionDomainRepository revisionDomains;
    private final KnowledgeRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgeIngestAnomalyRepository anomalies;
    private final KnowledgeMaterialGrantRepository grants;
    private final KnowledgeArtifactRepository artifactRepo;
    private final KnowledgeAnalysisRunRepository analysisRunRepo;
    private final KnowledgeAnalysisStepRunRepository stepRunRepo;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeArtifactService artifacts;
    private final KnowledgeAnalysisRunService analysisRuns;
    private final IdentityService identityService;
    private final KnowledgeAuditService audit;
    private final ObjectProvider<AttachmentStore> attachmentStore;
    private final KnowledgeProperties props;
    private final ObjectMapper mapper;

    /** 固定条带锁：同一来源实例内串行化幂等键与资料身份，避免跨节点以外的并发重复修订。 */
    private final Object[] locks = new Object[64];

    public KnowledgeIngestService(KnowledgeSourceInstanceRepository sources,
                                  KnowledgeSubmissionRepository submissions,
                                  KnowledgeMaterialRepository materials,
                                  KnowledgeMaterialRevisionRepository revisions,
                                  KnowledgeRevisionDomainRepository revisionDomains,
                                  KnowledgeRevisionContentTypeRepository revisionContentTypes,
                                  KnowledgeBusinessDomainRepository domains,
                                  KnowledgeContentTypeRepository contentTypes,
                                  KnowledgeIngestAnomalyRepository anomalies,
                                  KnowledgeMaterialGrantRepository grants,
                                  KnowledgeArtifactRepository artifactRepo,
                                  KnowledgeAnalysisRunRepository analysisRunRepo,
                                  KnowledgeAnalysisStepRunRepository stepRunRepo,
                                  KnowledgeAuthorizationService authorization,
                                  KnowledgeArtifactService artifacts,
                                  KnowledgeAnalysisRunService analysisRuns,
                                  IdentityService identityService,
                                  KnowledgeAuditService audit,
                                  ObjectProvider<AttachmentStore> attachmentStore,
                                  KnowledgeProperties props,
                                  ObjectMapper mapper) {
        this.sources = sources;
        this.submissions = submissions;
        this.materials = materials;
        this.revisions = revisions;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.anomalies = anomalies;
        this.grants = grants;
        this.artifactRepo = artifactRepo;
        this.analysisRunRepo = analysisRunRepo;
        this.stepRunRepo = stepRunRepo;
        this.authorization = authorization;
        this.artifacts = artifacts;
        this.analysisRuns = analysisRuns;
        this.identityService = identityService;
        this.audit = audit;
        this.attachmentStore = attachmentStore;
        this.props = props;
        this.mapper = mapper;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    public ReceiptView submit(IngestCommand command) {
        return submit(command, actor(), false);
    }

    /**
     * M1 同步运行入口：显式提交身份（来源实例维护人）。幂等指纹含提交身份，
     * 同一来源实例的同步提交身份稳定，重放判定不受影响。
     */
    ReceiptView submitAs(IngestCommand command, String actor) {
        return submit(command, actor, true);
    }

    private ReceiptView submit(IngestCommand command, String actor, boolean sync) {
        Normalized n = normalize(command, actor, sync);
        String fingerprint = fingerprint(n);
        String submissionLock = "sub:" + n.sourceInstanceId + ":" + n.submissionKey;
        String identityLock = "mat:" + n.sourceInstanceId + ":"
                + (n.sourceRecordId == null ? "submission:" + n.submissionKey : n.sourceRecordId);
        int submissionIndex = lockIndex(submissionLock);
        int identityIndex = lockIndex(identityLock);
        synchronized (locks[Math.min(submissionIndex, identityIndex)]) {
            synchronized (locks[Math.max(submissionIndex, identityIndex)]) {
                return register(n, fingerprint, sync);
            }
        }
    }

    // ---------------- 资料删除 ----------------

    /**
     * 资料硬删除：ADMIN/维护人/MANAGE 授权可删（与网关一致，无权按 404 处理）；
     * 存在排队/执行中的分析任务时拒绝，避免执行线程读到已删数据。
     * 级联清理授权、接收记录、分析任务与步骤、解析产物、分类挂接、修订，最后按孤儿守卫
     * 清理原件落盘；批次历史与已回流知识的证据链保留（仅作历史引用）。派生删除须整体
     * 事务包裹（否则 Spring Data 报 "No EntityManager with actual transaction available"），
     * 原件清理失败只留孤儿文件，不阻塞删除。
     */
    @Transactional
    public void deleteMaterial(String materialId) {
        String actor = actor();
        KnowledgeMaterialEntity material = materials.findById(materialId).orElse(null);
        if (!authorization.canManageMaterial(material)) {
            audit.record(actor, "material", materialId, "DELETE", false, "ACL_DENY");
            throw new DevMindException(ErrorCode.NOT_FOUND, "资料不存在或无权访问");
        }
        List<KnowledgeAnalysisRunEntity> runs = analysisRunRepo.findByMaterialIdOrderByCreatedAtDesc(materialId);
        boolean active = runs.stream().anyMatch(r ->
                KnowledgeAnalysisRunEntity.STATUS_QUEUED.equals(r.getStatus())
                        || KnowledgeAnalysisRunEntity.STATUS_RUNNING.equals(r.getStatus()));
        if (active) {
            throw new DevMindException(ErrorCode.CONFLICT, "资料存在排队/执行中的分析任务，待结束后再删除");
        }
        List<KnowledgeMaterialRevisionEntity> materialRevisions =
                revisions.findByMaterialIdOrderByRevisionNoDesc(materialId);

        grants.deleteByMaterialId(materialId);
        submissions.deleteByMaterialId(materialId);
        for (KnowledgeAnalysisRunEntity run : runs) {
            stepRunRepo.deleteByRunId(run.getId());
        }
        analysisRunRepo.deleteAll(runs);
        Set<String> attachmentIds = new LinkedHashSet<>();
        for (KnowledgeMaterialRevisionEntity revision : materialRevisions) {
            artifactRepo.deleteByRevisionId(revision.getId());
            revisionDomains.deleteByRevisionId(revision.getId());
            revisionContentTypes.deleteByRevisionId(revision.getId());
            if (revision.getAttachmentId() != null) {
                attachmentIds.add(revision.getAttachmentId());
            }
        }
        revisions.deleteAll(materialRevisions);
        materials.delete(material);

        // 原件放最后：守卫要求修订引用已解除（孤儿）才放行落盘删除；失败仅留孤儿，不覆盖删除结果。
        AttachmentStore store = attachmentStore.getIfAvailable();
        for (String attachmentId : attachmentIds) {
            try {
                if (store != null && !revisions.existsByAttachmentId(attachmentId)) {
                    store.deleteManaged(attachmentId, MANAGED_BY);
                }
            } catch (RuntimeException e) {
                log.warn("资料删除后原件清理失败，留待孤儿清理: attachmentId={} err={}", attachmentId, e.getMessage());
            }
        }
        audit.record(actor, "material", materialId, "DELETE", true,
                "revisions=" + materialRevisions.size());
        log.info("知识资料已删除: materialId={} revisions={} actor={}", materialId, materialRevisions.size(), actor);
    }

    // ---------------- 登记主流程 ----------------

    private ReceiptView register(Normalized n, String fingerprint, boolean sync) {
        KnowledgeSubmissionEntity sub = submissions
                .findBySourceInstanceIdAndSubmissionKey(n.sourceInstanceId, n.submissionKey)
                .orElse(null);
        if (!sync) {
            if (sub != null && !n.actor.equals(sub.getSubmittedBy())) {
                throw new DevMindException(ErrorCode.NOT_FOUND, "接收记录不存在或无权访问");
            }
            String recordId = n.sourceRecordId != null ? n.sourceRecordId
                    : sub == null ? null : sub.getSourceRecordId();
            if (recordId != null) {
                materials.findBySourceInstanceIdAndSourceRecordId(n.sourceInstanceId, recordId)
                        .filter(material -> !authorization.canManageMaterial(material))
                        .ifPresent(material -> {
                            throw new DevMindException(ErrorCode.NOT_FOUND, "资料不存在或无权修改");
                        });
            }
        }
        if (sub != null) {
            boolean sameRequest = fingerprint.equals(sub.getRequestFingerprint());
            if (KnowledgeSubmissionEntity.STATUS_REGISTERED.equals(sub.getStatus())) {
                if (!sameRequest) {
                    throw new DevMindException(ErrorCode.CONFLICT,
                            "相同幂等键对应不同请求内容，不能复用接收结果；请使用新的 submissionKey");
                }
                audit.record(n.actor, "submission", sub.getId(), "SUBMIT_REPLAY", true, null);
                return receipt(sub, true);
            }
            if (KnowledgeSubmissionEntity.STATUS_ANOMALY.equals(sub.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "该提交存在源修订冲突，等待异常核查");
            }
            // REJECTED 允许修正后同键重试（更新指纹与快照）；RECEIVED=上次中断，要求同请求继续。
            if (!sameRequest) {
                if (!KnowledgeSubmissionEntity.STATUS_REJECTED.equals(sub.getStatus())) {
                    throw new DevMindException(ErrorCode.CONFLICT,
                            "相同幂等键对应不同请求内容，不能复用接收结果；请使用新的 submissionKey");
                }
                sub.setRequestFingerprint(fingerprint);
                sub.setProtocolVersion(n.protocolVersion);
                sub.setSourceRevision(n.sourceRevision);
                sub.setContentDigest(sha256(n.bytes));
                sub.setAccessScopeSnapshot(accessSnapshot(n));
                if (n.sourceRecordId != null) {
                    sub.setSourceRecordId(n.sourceRecordId);
                }
            }
            sub.setStatus(KnowledgeSubmissionEntity.STATUS_RECEIVED);
            sub.setError(null);
            sub.setDecidedAt(null);
        } else {
            sub = new KnowledgeSubmissionEntity();
            sub.setId(KnowledgeIds.of("sub"));
            sub.setSourceInstanceId(n.sourceInstanceId);
            sub.setSubmissionKey(n.submissionKey);
            sub.setRequestFingerprint(fingerprint);
            sub.setProtocolVersion(n.protocolVersion);
            sub.setSourceRecordId(n.sourceRecordId == null ? KnowledgeIds.of("rec") : n.sourceRecordId);
            sub.setSourceRevision(n.sourceRevision);
            sub.setContentDigest(sha256(n.bytes));
            sub.setSubmittedBy(n.actor);
            sub.setAccessScopeSnapshot(accessSnapshot(n));
            sub.setStatus(KnowledgeSubmissionEntity.STATUS_RECEIVED);
            sub.setReceivedAt(Instant.now());
            sub = submissions.save(sub);
        }
        String recordId = sub.getSourceRecordId();

        String attachmentId = null;
        KnowledgeMaterialEntity material = null;
        boolean materialCreated = false;
        try {
            material = materials
                    .findBySourceInstanceIdAndSourceRecordId(n.sourceInstanceId, recordId)
                    .orElse(null);
            if (material == null) {
                material = newMaterial(n, recordId);
                material = materials.save(material);
                materialCreated = true;
            } else {
                tightenSensitivity(material, n.sensitivity);
                material.setUpdatedAt(Instant.now());
                material = materials.save(material);
            }

            RevisionDecision decision = decideRevision(material, n, sub);
            KnowledgeMaterialRevisionEntity revision = decision.revision();
            boolean reuse = decision.reuse();

            if (!reuse) {
                if (n.file()) {
                    AttachmentStore store = attachmentStore.getIfAvailable();
                    if (store == null) {
                        throw new DevMindException(ErrorCode.INTERNAL, "附件存储未装配，无法登记文件原件");
                    }
                    attachmentId = store.storeManaged(new ByteArrayInputStream(n.bytes), n.bytes.length,
                            n.originalName(), n.fileContentType(), n.actor, n.tagsCsv(), n.title(), MANAGED_BY);
                    revision.setAttachmentId(attachmentId);
                }
                revision = revisions.save(revision);
                saveClassifications(revision.getId(), n);
                KnowledgeArtifactEntity artifact = artifacts.parse(revision, n.bytes);
                log.info("知识资料已接收: submissionId={} materialId={} revisionId={} format={} parse={} artifact={}",
                        sub.getId(), material.getId(), revision.getId(), revision.getFormat(),
                        revision.getParseStatus(), artifact.getStatus());
            } else if (artifacts.latest(revision.getId()).isEmpty()) {
                // 断点重试：修订已登记但上次解析未落产物，补跑一次（已有产物则保持证据不动）。
                artifacts.parse(revision, n.bytes);
            }

            solidateAnalysis(revision, sub, reuse ? reuseSelection(revision, n) : n.selection, n.actor);

            sub.setMaterialId(material.getId());
            sub.setRevisionId(revision.getId());
            sub.setStatus(KnowledgeSubmissionEntity.STATUS_REGISTERED);
            sub.setDecidedAt(Instant.now());
            submissions.save(sub);
            audit.record(n.actor, "submission", sub.getId(), "SUBMIT", true, null);
            return receipt(sub, sync && reuse);
        } catch (DevMindException e) {
            fail(sub, e.getMessage());
            compensate(attachmentId);
            discardEmptyMaterial(material, materialCreated);
            audit.record(n.actor, "submission", sub.getId(), "SUBMIT", false, e.getMessage());
            throw e;
        } catch (RuntimeException e) {
            String message = "知识接收失败: " + e.getMessage();
            fail(sub, message);
            compensate(attachmentId);
            discardEmptyMaterial(material, materialCreated);
            audit.record(n.actor, "submission", sub.getId(), "SUBMIT", false, message);
            throw new DevMindException(ErrorCode.INTERNAL, message, e);
        }
    }

    private KnowledgeMaterialEntity newMaterial(Normalized n, String recordId) {
        KnowledgeMaterialEntity material = new KnowledgeMaterialEntity();
        material.setId(KnowledgeIds.of("mat"));
        material.setSourceInstanceId(n.sourceInstanceId);
        material.setSourceRecordId(recordId);
        material.setMaintainer(n.maintainer);
        material.setAccessMode(n.accessMode);
        material.setSensitivity(n.sensitivity);
        material.setProjectId(KnowledgeMaterialEntity.ACCESS_PROJECT.equals(n.accessMode) ? n.projectId : null);
        material.setStatus(KnowledgeMaterialEntity.STATUS_ACTIVE);
        material.setCreatedAt(Instant.now());
        material.setUpdatedAt(Instant.now());
        return material;
    }

    private void tightenSensitivity(KnowledgeMaterialEntity material, String incoming) {
        if (rank(incoming) > rank(material.getSensitivity())) {
            material.setSensitivity(incoming);
        }
    }

    private static int rank(String sensitivity) {
        return switch (sensitivity == null ? "" : sensitivity) {
            case "INTERNAL" -> 1;
            case "CONFIDENTIAL" -> 2;
            case "RESTRICTED" -> 3;
            default -> 0;
        };
    }

    private RevisionDecision decideRevision(KnowledgeMaterialEntity material, Normalized n,
                                            KnowledgeSubmissionEntity sub) {
        if (n.sourceRevision != null) {
            Optional<KnowledgeMaterialRevisionEntity> existing =
                    revisions.findByMaterialIdAndSourceRevision(material.getId(), n.sourceRevision);
            if (existing.isPresent()) {
                KnowledgeMaterialRevisionEntity rev = existing.get();
                if (sha256(n.bytes).equals(rev.getContentDigest())) {
                    return new RevisionDecision(rev, true);
                }
                KnowledgeIngestAnomalyEntity anomaly = new KnowledgeIngestAnomalyEntity();
                anomaly.setSourceInstanceId(n.sourceInstanceId);
                anomaly.setSourceRecordId(sub.getSourceRecordId());
                anomaly.setSourceRevision(n.sourceRevision);
                anomaly.setExistingRevisionId(rev.getId());
                anomaly.setIncomingDigest(sha256(n.bytes));
                anomaly.setDetails("同一源修订号 " + n.sourceRevision + " 对应不同内容；保留原修订，等待人工核查");
                anomaly.setStatus(KnowledgeIngestAnomalyEntity.STATUS_OPEN);
                anomaly.setCreatedAt(Instant.now());
                anomalies.save(anomaly);
                sub.setStatus(KnowledgeSubmissionEntity.STATUS_ANOMALY);
                sub.setError(anomaly.getDetails());
                sub.setDecidedAt(Instant.now());
                submissions.save(sub);
                throw new DevMindException(ErrorCode.CONFLICT, anomaly.getDetails());
            }
            int next = nextRevisionNo(material.getId());
            return new RevisionDecision(newRevision(material, n, sub, next), false);
        }
        Optional<KnowledgeMaterialRevisionEntity> latest =
                revisions.findFirstByMaterialIdOrderByRevisionNoDesc(material.getId());
        if (latest.isPresent() && sha256(n.bytes).equals(latest.get().getContentDigest())) {
            return new RevisionDecision(latest.get(), true);
        }
        int next = latest.map(r -> r.getRevisionNo() + 1).orElse(1);
        return new RevisionDecision(newRevision(material, n, sub, next), false);
    }

    private int nextRevisionNo(String materialId) {
        return revisions.findFirstByMaterialIdOrderByRevisionNoDesc(materialId)
                .map(r -> r.getRevisionNo() + 1).orElse(1);
    }

    private KnowledgeMaterialRevisionEntity newRevision(KnowledgeMaterialEntity material, Normalized n,
                                                        KnowledgeSubmissionEntity sub, int revisionNo) {
        KnowledgeMaterialRevisionEntity revision = new KnowledgeMaterialRevisionEntity();
        revision.setId(KnowledgeIds.of("rev"));
        revision.setMaterialId(material.getId());
        revision.setRevisionNo(revisionNo);
        revision.setSourceRevision(n.sourceRevision);
        revision.setContentDigest(sha256(n.bytes));
        revision.setContentSnapshot(n.content);
        revision.setTitle(n.title);
        revision.setFormat(n.format);
        revision.setSourceLocation(n.sourceLocation);
        revision.setSourceUrl(n.sourceUrl);
        revision.setSourceUpdatedAt(n.sourceUpdatedAt);
        revision.setCollectedAt(n.collectedAt == null ? Instant.now() : n.collectedAt);
        revision.setSourceFieldsJson(n.sourceFieldsJson);
        revision.setTags(n.tagsCsv);
        revision.setCreatedBy(n.actor);
        revision.setCreatedAt(Instant.now());
        revision.setParseStatus(KnowledgeMaterialRevisionEntity.PARSE_PENDING);
        revision.setBusinessDomainPending(n.businessDomains.isEmpty());
        revision.setContentTypePending(n.contentTypes.isEmpty());
        return revision;
    }

    private void saveClassifications(String revisionId, Normalized n) {
        for (int i = 0; i < n.businessDomains.size(); i++) {
            revisionDomains.save(new KnowledgeRevisionDomainEntity(
                    revisionId, n.businessDomains.get(i), n.valueSource, i == 0));
        }
        for (int i = 0; i < n.contentTypes.size(); i++) {
            revisionContentTypes.save(new KnowledgeRevisionContentTypeEntity(
                    revisionId, n.contentTypes.get(i), n.valueSource, i == 0));
        }
    }

    /**
     * 复用已有修订时沿用其已记录选链；仅当本次显式带 templateVersionId 才重新选链。
     * 自动收集对同一修订的重放不改写既有选择，避免重复提交换链。
     */
    private KnowledgeAnalysisRunService.Selection reuseSelection(
            KnowledgeMaterialRevisionEntity revision, Normalized n) {
        if (n.explicitTemplateVersionId != null) {
            return n.selection;
        }
        if (KnowledgeAnalysisRunEntity.MODE_TEMPLATE.equals(revision.getAnalysisMode())
                && revision.getAnalysisTemplateVersionId() != null) {
            return analysisRuns.restore(revision.getAnalysisTemplateVersionId(),
                    KnowledgeAnalysisRunEntity.SOURCE_AUTO);
        }
        return KnowledgeAnalysisRunService.Selection.basic(KnowledgeAnalysisRunEntity.SOURCE_AUTO);
    }

    /**
     * FR-11 任务固化：模板选链创建运行与步骤快照（同版本不重复建），并把实际选链
     * 写到修订与本次提交记录；BASIC 只记录模式与清空指针。
     */
    private void solidateAnalysis(KnowledgeMaterialRevisionEntity revision,
                                  KnowledgeSubmissionEntity sub,
                                  KnowledgeAnalysisRunService.Selection selection, String actor) {
        String runId = null;
        if (selection != null && selection.isTemplate()) {
            boolean sameVersion = revision.getAnalysisRunId() != null
                    && selection.version().getId().equals(revision.getAnalysisTemplateVersionId());
            runId = sameVersion ? revision.getAnalysisRunId()
                    : analysisRuns.createRun(revision, sub.getId(), selection, actor).getId();
        }
        analysisRuns.recordSelection(revision, sub, selection, runId);
        revisions.save(revision);
    }

    private void fail(KnowledgeSubmissionEntity sub, String message) {
        if (KnowledgeSubmissionEntity.STATUS_ANOMALY.equals(sub.getStatus())) {
            return;
        }
        sub.setStatus(KnowledgeSubmissionEntity.STATUS_REJECTED);
        sub.setError(message == null ? "接收失败" : message);
        sub.setDecidedAt(Instant.now());
        submissions.save(sub);
    }

    /** 本次新建但尚未被修订引用时删除孤儿原件；守卫/存储异常不覆盖原始错误。 */
    private void compensate(String attachmentId) {
        if (attachmentId == null) {
            return;
        }
        try {
            AttachmentStore store = attachmentStore.getIfAvailable();
            if (store != null) {
                store.deleteManaged(attachmentId, MANAGED_BY);
            }
        } catch (RuntimeException e) {
            log.warn("知识原件补偿删除失败，留待孤儿清理: attachmentId={} err={}", attachmentId, e.getMessage());
        }
    }

    /** 本次新建且尚无任何修订的资料，失败后不留空壳；已有修订的资料保持不动。 */
    private void discardEmptyMaterial(KnowledgeMaterialEntity material, boolean created) {
        if (material == null || !created) {
            return;
        }
        try {
            if (revisions.findFirstByMaterialIdOrderByRevisionNoDesc(material.getId()).isEmpty()) {
                materials.deleteById(material.getId());
            }
        } catch (RuntimeException e) {
            log.warn("知识空资料清理失败: materialId={} err={}", material.getId(), e.getMessage());
        }
    }

    private ReceiptView receipt(KnowledgeSubmissionEntity sub, boolean replay) {
        KnowledgeMaterialRevisionEntity revision = sub.getRevisionId() == null ? null
                : revisions.findById(sub.getRevisionId()).orElse(null);
        return new ReceiptView(sub.getId(), sub.getSourceInstanceId(), sub.getSourceRecordId(),
                sub.getMaterialId(), sub.getRevisionId(), revision == null ? 0 : revision.getRevisionNo(),
                sub.getSourceRevision(), sub.getStatus(),
                revision == null ? null : revision.getParseStatus(), replay,
                sub.getAnalysisMode(), sub.getAnalysisTemplateKey(),
                sub.getAnalysisTemplateVersion(), sub.getAnalysisRunId());
    }

    // ---------------- 归一与校验 ----------------

    private Normalized normalize(IngestCommand c, String actor, boolean sync) {
        if (c == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "提交内容不能为空");
        }
        String protocolVersion = required(c.protocolVersion(), "protocolVersion", 16);
        String submissionKey = required(c.submissionKey(), "submissionKey", 128);
        String sourceInstanceId = c.sourceInstanceId() == null || c.sourceInstanceId().isBlank()
                ? KnowledgeSourceInstanceEntity.MANUAL_ID : c.sourceInstanceId().trim();
        KnowledgeSourceInstanceEntity source = sources.findById(sourceInstanceId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "来源实例不存在: " + sourceInstanceId));
        if (!sync && !KnowledgeSourceInstanceEntity.MANUAL_ID.equals(sourceInstanceId)
                && !actor.equals(source.getMaintainer()) && !authorization.isAdmin()) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "来源实例不存在或无权提交");
        }
        if (!KnowledgeSourceInstanceEntity.STATUS_ACTIVE.equals(source.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "来源实例已停用: " + sourceInstanceId);
        }
        // M1：来源类型须与实例插件一致（手工实例 pluginId=manual，保持 M0 的 MANUAL 语义）
        String sourceType = c.sourceType() == null || c.sourceType().isBlank()
                ? source.getPluginId().toUpperCase(Locale.ROOT)
                : c.sourceType().trim().toUpperCase(Locale.ROOT);
        if (!sourceType.equalsIgnoreCase(source.getPluginId())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "sourceType 与来源实例插件不匹配: " + sourceType + " != " + source.getPluginId());
        }
        String title = required(c.title(), "title", 500);
        byte[] bytes;
        String format;
        if (c.fileBytes() != null) {
            bytes = c.fileBytes();
            format = KnowledgeFileSupport.formatOfFile(c.originalName());
            KnowledgeFileSupport.validateContent(format, bytes);
        } else {
            String content = c.content();
            if (content == null || content.isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "内容与文件至少提交一项");
            }
            format = KnowledgeFileSupport.formatOfText(c.format());
            bytes = content.getBytes(StandardCharsets.UTF_8);
            KnowledgeFileSupport.validateContent(format, bytes);
        }
        long maxBytes = (long) props.getMaxContentMb() * 1024 * 1024;
        if (bytes.length > maxBytes) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "提交内容超过上限 " + props.getMaxContentMb() + "MB");
        }
        String accessMode = c.accessMode() == null || c.accessMode().isBlank()
                ? KnowledgeMaterialEntity.ACCESS_PRIVATE : c.accessMode().trim().toUpperCase(Locale.ROOT);
        if (!KnowledgeMaterialEntity.ACCESS_PRIVATE.equals(accessMode)
                && !KnowledgeMaterialEntity.ACCESS_PROJECT.equals(accessMode)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "accessMode 仅支持 PRIVATE/PROJECT");
        }
        String projectId = blankToNull(c.projectId());
        if (KnowledgeMaterialEntity.ACCESS_PROJECT.equals(accessMode) && projectId == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目范围资料必须提供 projectId");
        }
        String sensitivity = c.sensitivity() == null || c.sensitivity().isBlank()
                ? KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED
                : c.sensitivity().trim().toUpperCase(Locale.ROOT);
        if (!SENSITIVITY.contains(sensitivity)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "sensitivity 仅支持 NORMAL/INTERNAL/CONFIDENTIAL/RESTRICTED");
        }
        String valueSource = c.valueSource() == null || c.valueSource().isBlank()
                ? KnowledgeRevisionDomainEntity.SOURCE_ORIGINAL
                : c.valueSource().trim().toUpperCase(Locale.ROOT);
        if (!VALUE_SOURCES.contains(valueSource)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "valueSource 仅支持 ORIGINAL/SUGGESTED/CONFIRMED");
        }
        List<String> businessDomains = validCodes(c.businessDomains(), true);
        List<String> contentTypes = validCodes(c.contentTypes(), false);
        String explicitTemplateVersionId = blankToNull(c.analysisTemplateVersionId());
        KnowledgeAnalysisRunService.Selection selection;
        if (explicitTemplateVersionId != null) {
            selection = analysisRuns.resolve(explicitTemplateVersionId, businessDomains, contentTypes,
                    KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        } else if (!KnowledgeSourceInstanceEntity.MANUAL_ID.equals(sourceInstanceId)) {
            // 自动收集按内容类型 + 业务领域匹配默认链；未知/不唯一即 BASIC 并保留待确认标记。
            selection = analysisRuns.autoSelect(businessDomains, contentTypes);
        } else {
            selection = KnowledgeAnalysisRunService.Selection.basic(
                    KnowledgeAnalysisRunEntity.SOURCE_MANUAL);
        }
        String sourceFieldsJson = null;
        if (c.sourceFields() != null && !c.sourceFields().isEmpty()) {
            try {
                sourceFieldsJson = mapper.writeValueAsString(c.sourceFields());
            } catch (RuntimeException e) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "sourceFields 不是有效 JSON: " + e.getMessage());
            }
        }
        return new Normalized(protocolVersion, sourceInstanceId, submissionKey,
                blankToNull(c.sourceRecordId()), blankToNull(c.sourceRevision()), title, format,
                c.fileBytes() != null, c.content(), bytes, sanitizeName(c.originalName()),
                blankToDefault(c.fileContentType(), "application/octet-stream"),
                blankToNull(c.sourceUrl()), blankToNull(c.sourceLocation()),
                parseTime(c.sourceUpdatedAt(), "sourceUpdatedAt"), parseTime(c.collectedAt(), "collectedAt"),
                businessDomains, contentTypes, valueSource, normalizeTags(c.tags()),
                accessMode, sensitivity, projectId, sourceFieldsJson,
                blankToDefault(c.maintainer(), actor), actor,
                explicitTemplateVersionId, selection);
    }

    private List<String> validCodes(List<String> codes, boolean businessDomain) {
        if (codes == null || codes.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String raw : codes) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String code = raw.trim().toUpperCase(Locale.ROOT);
            if (!unique.add(code)) {
                continue;
            }
            boolean exists = businessDomain
                    ? domains.findById(code).map(d -> KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(d.getStatus())).orElse(false)
                    : contentTypes.findById(code).map(c -> KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(c.getStatus())).orElse(false);
            if (!exists) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        (businessDomain ? "业务领域" : "知识内容类型") + "编码不存在或已停用: " + code);
            }
            if (unique.size() > 20) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "分类值数量超过 20 个上限");
            }
        }
        return List.copyOf(unique);
    }

    private static String normalizeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String tag : tags) {
            if (tag == null) {
                continue;
            }
            String t = tag.trim();
            if (!t.isEmpty()) {
                unique.add(t);
            }
        }
        if (unique.isEmpty()) {
            return null;
        }
        String joined = String.join(",", unique);
        if (joined.length() > 1000) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "标签总长超过 1000 字符上限");
        }
        return joined;
    }

    private String accessSnapshot(Normalized n) {
        return "accessMode=" + n.accessMode
                + ";sensitivity=" + n.sensitivity
                + ";projectId=" + (n.projectId == null ? "" : n.projectId);
    }

    private String fingerprint(Normalized n) {
        String canonical = String.join("\u0000",
                n.protocolVersion, n.sourceInstanceId, n.submissionKey,
                n.sourceRecordId == null ? "" : n.sourceRecordId,
                n.sourceRevision == null ? "" : n.sourceRevision,
                n.title, n.format, sha256(n.bytes),
                String.join(",", n.businessDomains), String.join(",", n.contentTypes),
                n.valueSource, n.tagsCsv == null ? "" : n.tagsCsv,
                n.accessMode, n.sensitivity, n.projectId == null ? "" : n.projectId,
                n.sourceUrl == null ? "" : n.sourceUrl,
                n.sourceLocation == null ? "" : n.sourceLocation,
                n.sourceUpdatedAt == null ? "" : n.sourceUpdatedAt.toString(),
                n.collectedAt == null ? "" : n.collectedAt.toString(),
                n.sourceFieldsJson == null ? "" : n.sourceFieldsJson,
                n.maintainer, n.actor)
                + (n.explicitTemplateVersionId == null ? "" : "\u0000" + n.explicitTemplateVersionId);
        return sha256(canonical.getBytes(StandardCharsets.UTF_8));
    }

    private String actor() {
        return identityService.currentActor();
    }

    private int lockIndex(String key) {
        return Math.floorMod(key.hashCode(), locks.length);
    }

    // ---------------- 通用小工具 ----------------

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, field + " 不能为空");
        }
        String v = value.trim();
        if (v.length() > max) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, field + " 超过 " + max + " 字符上限");
        }
        return v;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String sanitizeName(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        String cleaned = name.replace('\\', '/');
        int slash = cleaned.lastIndexOf('/');
        if (slash >= 0) {
            cleaned = cleaned.substring(slash + 1);
        }
        cleaned = cleaned.trim();
        return cleaned.length() > 255 ? cleaned.substring(cleaned.length() - 255) : cleaned;
    }

    static Instant parseTime(String text, String field) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String value = text.trim();
        try {
            return LocalDateTime.parse(value, GLOBAL_TIME).atZone(ZoneId.systemDefault()).toInstant();
        } catch (RuntimeException ignored) {
            // 继续尝试 ISO
        }
        try {
            return Instant.parse(value);
        } catch (RuntimeException ignored) {
            // 继续尝试带时区
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    field + " 时间格式应为 yyyy-MM-dd HH:mm:ss 或 ISO-8601: " + text);
        }
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record RevisionDecision(KnowledgeMaterialRevisionEntity revision, boolean reuse) {
    }

    private record Normalized(String protocolVersion, String sourceInstanceId, String submissionKey,
                              String sourceRecordId, String sourceRevision, String title, String format,
                              boolean file, String content, byte[] bytes, String originalName, String fileContentType,
                              String sourceUrl, String sourceLocation, Instant sourceUpdatedAt,
                              Instant collectedAt, List<String> businessDomains, List<String> contentTypes,
                              String valueSource, String tagsCsv, String accessMode, String sensitivity,
                              String projectId, String sourceFieldsJson, String maintainer, String actor,
                              String explicitTemplateVersionId,
                              KnowledgeAnalysisRunService.Selection selection) {
    }
}
