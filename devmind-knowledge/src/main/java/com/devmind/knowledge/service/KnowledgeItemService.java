package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ApplicabilityInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.EvidenceInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemGrantRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.RelationRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ReviewRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemGrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.RelationView;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeEvidenceEntity;
import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import com.devmind.knowledge.model.KnowledgeItemEntity;
import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeItemStatus;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRelationEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeEvidenceRepository;
import com.devmind.knowledge.repo.KnowledgeItemApplicabilityRepository;
import com.devmind.knowledge.repo.KnowledgeItemGrantRepository;
import com.devmind.knowledge.repo.KnowledgeItemRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionDomainRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeRelationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * CAP-119 FR-05：知识草稿、提交、审核发布、适用性、证据、关系与结论授权。
 * 发布后的修订不可改写，变更须由 {@link #createDraftFrom(String)} 新建草稿。
 */
@Service
public class KnowledgeItemService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeItemService.class);

    private static final Set<String> LOCATOR_TYPES = Set.of(
            KnowledgeEvidenceEntity.LOCATOR_SECTION, KnowledgeEvidenceEntity.LOCATOR_PAGE,
            KnowledgeEvidenceEntity.LOCATOR_CELL, KnowledgeEvidenceEntity.LOCATOR_LINE);
    private static final Set<String> DIMENSIONS = KnowledgeItemApplicabilityEntity.KNOWN_DIMENSIONS;
    private static final Set<String> OPERATORS = Set.of(
            KnowledgeItemApplicabilityEntity.OP_EQ, KnowledgeItemApplicabilityEntity.OP_IN,
            KnowledgeItemApplicabilityEntity.OP_RANGE, KnowledgeItemApplicabilityEntity.OP_ALL,
            KnowledgeItemApplicabilityEntity.OP_UNKNOWN);
    private static final Set<String> VERSION_SENSITIVE_TYPES = Set.of("GUIDE", "PARAM", "TROUBLE");
    private static final Set<String> RELATION_TYPES = Set.of(
            KnowledgeRelationEntity.TYPE_DUPLICATE, KnowledgeRelationEntity.TYPE_SUPPLEMENT,
            KnowledgeRelationEntity.TYPE_PARALLEL, KnowledgeRelationEntity.TYPE_SUPERSEDE,
            KnowledgeRelationEntity.TYPE_CONFLICT);
    private static final Set<String> GRANT_SUBJECT_TYPES = Set.of(
            KnowledgeMaterialGrantEntity.SUBJECT_USER, KnowledgeMaterialGrantEntity.SUBJECT_ROLE);

    private static final List<String> SENSITIVITY_RANK = List.of(
            "NORMAL", "INTERNAL", "CONFIDENTIAL", "RESTRICTED");

    private final KnowledgeItemRepository items;
    private final KnowledgeItemRevisionRepository revisions;
    private final KnowledgeItemRevisionDomainRepository revisionDomains;
    private final KnowledgeItemRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeEvidenceRepository evidences;
    private final KnowledgeItemApplicabilityRepository applicability;
    private final KnowledgeItemGrantRepository itemGrants;
    private final KnowledgeRelationRepository relations;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository materialRevisions;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeItemAuthorizationService itemAuthorization;
    private final KnowledgeAuditService audit;
    private final KnowledgeItemViewAssembler views;
    private final ObjectMapper mapper;

    private final Object[] locks = new Object[64];

    public KnowledgeItemService(KnowledgeItemRepository items,
                                KnowledgeItemRevisionRepository revisions,
                                KnowledgeItemRevisionDomainRepository revisionDomains,
                                KnowledgeItemRevisionContentTypeRepository revisionContentTypes,
                                KnowledgeEvidenceRepository evidences,
                                KnowledgeItemApplicabilityRepository applicability,
                                KnowledgeItemGrantRepository itemGrants,
                                KnowledgeRelationRepository relations,
                                KnowledgeMaterialRepository materials,
                                KnowledgeMaterialRevisionRepository materialRevisions,
                                KnowledgeBusinessDomainRepository domains,
                                KnowledgeContentTypeRepository contentTypes,
                                KnowledgeAuthorizationService authorization,
                                KnowledgeItemAuthorizationService itemAuthorization,
                                KnowledgeAuditService audit,
                                KnowledgeItemViewAssembler views,
                                ObjectMapper mapper) {
        this.items = items;
        this.revisions = revisions;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.evidences = evidences;
        this.applicability = applicability;
        this.itemGrants = itemGrants;
        this.relations = relations;
        this.materials = materials;
        this.materialRevisions = materialRevisions;
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.authorization = authorization;
        this.itemAuthorization = itemAuthorization;
        this.audit = audit;
        this.views = views;
        this.mapper = mapper;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
    }

    // ---------------- 草稿 ----------------

    public ItemDetailView create(ItemDraftRequest request) {
        String actor = authorization.actor();
        validateTitle(request.title());
        validateConclusion(request.conclusion());
        Classification classification = validateClassification(request);
        List<NormalizedEvidence> evidence = normalizeEvidence(request.evidence());
        List<NormalizedApplicability> applicabilityRows = normalizeApplicability(request.applicability());

        Instant now = Instant.now();
        KnowledgeItemEntity item = new KnowledgeItemEntity();
        item.setId(KnowledgeIds.of("item"));
        item.setStatus(KnowledgeItemStatus.DRAFT);
        item.setLatestRevisionNo(1);
        item.setCreatedBy(actor);
        item.setCreatedAt(now);
        item.setUpdatedAt(now);

        KnowledgeItemRevisionEntity revision = new KnowledgeItemRevisionEntity();
        revision.setId(KnowledgeIds.of("irev"));
        revision.setItemId(item.getId());
        revision.setRevisionNo(1);
        revision.setTitle(request.title().trim());
        revision.setConclusion(request.conclusion());
        revision.setApplicabilitySummary(trimToNull(request.applicabilitySummary(), 10_000, "适用性摘要"));
        revision.setStatus(KnowledgeItemStatus.DRAFT);
        revision.setSensitivity(sensitivity(evidence));
        revision.setNeedsVerification(needsVerification(request, evidence));
        revision.setCreatedBy(actor);
        revision.setCreatedAt(now);
        revision.setUpstreamAnalysisRunId(trimToNull(request.upstreamAnalysisRunId(), 32, "上游分析运行 ID"));
        revision.setUpstreamInputRevisionIdsJson(upstreamInputRevisionIdsJson(request.upstreamInputRevisionIds()));
        revision.setUpstreamChatId(trimToNull(request.upstreamChatId(), 32, "来源问答会话 ID"));
        revision.setUpstreamChatSeqsJson(upstreamChatSeqsJson(request.upstreamChatSeqs()));

        items.save(item);
        revisions.save(revision);
        saveClassification(revision.getId(), classification);
        saveSuggestedClassification(revision.getId(), request.suggestedBusinessDomains(),
                request.suggestedContentTypes());
        saveEvidence(revision.getId(), evidence, actor, now);
        saveApplicability(revision.getId(), applicabilityRows, actor, now);
        audit.record(actor, "knowledge-item-revision", revision.getId(), "CREATE_DRAFT", true, item.getId());
        return detail(item);
    }

    /** 保存草稿：证据/适用性/分类全量替换，派生 delete 查询必须有外层事务。 */
    @Transactional
    public ItemRevisionView saveDraft(String revisionId, ItemDraftRequest request) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        KnowledgeItemEntity item = requireItem(revision.getItemId());
        synchronized (lockFor(item.getId())) {
            if (!itemAuthorization.canRead(revision)) {
                deny(revision, "SAVE_DRAFT");
                throw notFound();
            }
            if (!KnowledgeItemStatus.DRAFT.equals(revision.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "已提交审核或已发布的修订不可修改，请创建新草稿");
            }
            if (!itemAuthorization.canEdit(revision)) {
                throw new DevMindException(ErrorCode.FORBIDDEN, "仅作者或管理员可修改草稿");
            }
            validateTitle(request.title());
            validateConclusion(request.conclusion());
            Classification classification = validateClassification(request);
            List<NormalizedEvidence> evidence = normalizeEvidence(request.evidence());
            List<NormalizedApplicability> applicabilityRows = normalizeApplicability(request.applicability());

            revision.setTitle(request.title().trim());
            revision.setConclusion(request.conclusion());
            revision.setApplicabilitySummary(trimToNull(request.applicabilitySummary(), 10_000, "适用性摘要"));
            revision.setSensitivity(sensitivity(evidence));
            revision.setNeedsVerification(needsVerification(request, evidence));
            revision.setUpstreamAnalysisRunId(trimToNull(request.upstreamAnalysisRunId(), 32, "上游分析运行 ID"));
            revision.setUpstreamInputRevisionIdsJson(upstreamInputRevisionIdsJson(request.upstreamInputRevisionIds()));
            revisions.save(revision);

            replaceClassification(revision.getId(), classification);
            saveSuggestedClassification(revision.getId(), request.suggestedBusinessDomains(),
                    request.suggestedContentTypes());
            evidences.deleteByItemRevisionId(revision.getId());
            saveEvidence(revision.getId(), evidence, authorization.actor(), Instant.now());
            applicability.deleteByItemRevisionId(revision.getId());
            saveApplicability(revision.getId(), applicabilityRows, authorization.actor(), Instant.now());

            item.setUpdatedAt(Instant.now());
            items.save(item);
            audit.record(authorization.actor(), "knowledge-item-revision", revisionId, "SAVE_DRAFT", true, null);
            return views.revision(revision, true);
        }
    }

    public ItemRevisionView submit(String revisionId) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        KnowledgeItemEntity item = requireItem(revision.getItemId());
        synchronized (lockFor(item.getId())) {
            if (!KnowledgeItemStatus.DRAFT.equals(revision.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "草稿已提交，不能重复提交");
            }
            if (!itemAuthorization.canEdit(revision)) {
                if (itemAuthorization.canRead(revision)) {
                    throw new DevMindException(ErrorCode.FORBIDDEN, "仅作者或管理员可提交草稿");
                }
                deny(revision, "SUBMIT");
                throw notFound();
            }
            revision.setStatus(KnowledgeItemStatus.PENDING_REVIEW);
            revision.setSubmittedAt(Instant.now());
            revisions.save(revision);
            item.setStatus(KnowledgeItemStatus.PENDING_REVIEW);
            item.setUpdatedAt(Instant.now());
            items.save(item);
            audit.record(authorization.actor(), "knowledge-item-revision", revisionId, "SUBMIT", true, null);
            return views.revision(revision, true);
        }
    }

    // ---------------- 审核发布 ----------------

    public ItemRevisionView review(String revisionId, ReviewRequest request) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        KnowledgeItemEntity item = requireItem(revision.getItemId());
        String action = request.action() == null ? "" : request.action().trim().toUpperCase(Locale.ROOT);
        synchronized (lockFor(item.getId())) {
            if (!itemAuthorization.canReview(revision)) {
                deny(revision, "REVIEW");
                throw notFound();
            }
            if (KnowledgeItemStatus.ACTION_ARCHIVE.equals(action)) {
                return archive(revision, item, request.comment());
            }
            if (!KnowledgeItemStatus.PENDING_REVIEW.equals(revision.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "只有待审核修订可审核/发布");
            }
            switch (action) {
                case KnowledgeItemStatus.ACTION_PUBLISH -> {
                    return publish(revision, item, request.comment());
                }
                case KnowledgeItemStatus.ACTION_RETURN -> {
                    return returnToAuthor(revision, item, request.comment());
                }
                default -> throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "action 仅支持 PUBLISH/RETURN/ARCHIVE");
            }
        }
    }

    private ItemRevisionView publish(KnowledgeItemRevisionEntity revision, KnowledgeItemEntity item,
                                     String comment) {
        List<KnowledgeEvidenceEntity> evidence = evidences.findByItemRevisionIdOrderByIdAsc(revision.getId());
        if (evidence.isEmpty()) {
            throw new DevMindException(ErrorCode.CONFLICT, "缺证草稿不可发布，请补充原文证据");
        }
        List<KnowledgeItemRevisionDomainEntity> domainsRows =
                revisionDomains.findByItemRevisionId(revision.getId());
        List<KnowledgeItemRevisionContentTypeEntity> typeRows =
                revisionContentTypes.findByItemRevisionId(revision.getId());
        String primaryDomain = primaryCode(domainsRows.stream()
                .map(d -> new CodeRow(d.getCode(), d.getValueSource(), d.isPrimaryFlag())).toList());
        String primaryType = primaryCode(typeRows.stream()
                .map(c -> new CodeRow(c.getCode(), c.getValueSource(), c.isPrimaryFlag())).toList());
        if (primaryDomain == null || primaryType == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "发布前须确认主业务领域和主知识内容类型");
        }
        if (VERSION_SENSITIVE_TYPES.contains(primaryType)) {
            boolean hasVersion = applicability.findByItemRevisionIdOrderByIdAsc(revision.getId()).stream()
                    .anyMatch(this::isConfirmedVersion);
            if (!hasVersion) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "版本敏感条目（操作指南/参数配置/故障案例）须确认适用版本或可复核的版本范围");
            }
        }
        for (KnowledgeEvidenceEntity e : evidence) {
            boolean readable;
            try {
                readable = authorization.canReadRevision(e.getMaterialRevisionId());
            } catch (RuntimeException ex) {
                readable = false;
            }
            if (!readable) {
                deny(revision, "PUBLISH_EVIDENCE");
                throw new DevMindException(ErrorCode.NOT_FOUND, "存在无权读取的证据资料，不能发布");
            }
        }

        Instant now = Instant.now();
        revision.setStatus(KnowledgeItemStatus.PUBLISHED);
        revision.setPublishedAt(now);
        revision.setReviewedBy(authorization.actor());
        revision.setReviewedAt(now);
        revision.setReviewComment(trimToNull(comment, 2000, "审核意见"));
        revision.setEffectiveScopeSnapshot(scopeSnapshot(evidence));
        revisions.save(revision);

        item.setCurrentPublishedRevisionId(revision.getId());
        item.setPrimaryDomainCode(primaryDomain);
        item.setPrimaryContentTypeCode(primaryType);
        item.setStatus(KnowledgeItemStatus.PUBLISHED);
        item.setUpdatedAt(now);
        items.save(item);
        audit.record(authorization.actor(), "knowledge-item-revision", revision.getId(), "PUBLISH", true,
                item.getId());
        return views.revision(revision, true);
    }

    private ItemRevisionView returnToAuthor(KnowledgeItemRevisionEntity revision, KnowledgeItemEntity item,
                                            String comment) {
        revision.setStatus(KnowledgeItemStatus.DRAFT);
        revision.setReviewedBy(authorization.actor());
        revision.setReviewedAt(Instant.now());
        revision.setReviewComment(trimToNull(comment, 2000, "审核意见"));
        revision.setSubmittedAt(null);
        revisions.save(revision);
        item.setStatus(KnowledgeItemStatus.DRAFT);
        item.setUpdatedAt(Instant.now());
        items.save(item);
        audit.record(authorization.actor(), "knowledge-item-revision", revision.getId(), "RETURN", true,
                comment);
        return views.revision(revision, true);
    }

    private ItemRevisionView archive(KnowledgeItemRevisionEntity revision, KnowledgeItemEntity item,
                                     String comment) {
        if (!KnowledgeItemStatus.PUBLISHED.equals(revision.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "只有已发布修订可归档");
        }
        revision.setStatus(KnowledgeItemStatus.ARCHIVED);
        revision.setReviewedBy(authorization.actor());
        revision.setReviewedAt(Instant.now());
        revision.setReviewComment(trimToNull(comment, 2000, "归档说明"));
        revisions.save(revision);
        if (revision.getId().equals(item.getCurrentPublishedRevisionId())) {
            item.setStatus(KnowledgeItemStatus.ARCHIVED);
        }
        item.setUpdatedAt(Instant.now());
        items.save(item);
        audit.record(authorization.actor(), "knowledge-item-revision", revision.getId(), "ARCHIVE", true,
                comment);
        return views.revision(revision, true);
    }

    // ---------------- 删除（FR-22） ----------------

    /**
     * FR-22 删除修订：DRAFT（含被退回后回到草稿）可由作者、审核人或 ADMIN 删除；
     * ARCHIVED 仅审核人/ADMIN 可删；PUBLISHED 任何角色不可删（发布即留痕，下线走归档），
     * PENDING_REVIEW 须先退回为草稿。级联清理分类挂接、适用性、证据、结论授权与关系行；
     * 最后一个修订删除后条目行随删，不留空壳。整体事务包裹，部分失败回滚。
     */
    @Transactional
    public void deleteRevision(String revisionId) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        KnowledgeItemEntity item = requireItem(revision.getItemId());
        synchronized (lockFor(item.getId())) {
            ensureRevisionDeletable(revision);
            cascadeDeleteRevision(revision);
            revisions.delete(revision);
            List<KnowledgeItemRevisionEntity> remaining =
                    revisions.findByItemIdOrderByRevisionNoDesc(item.getId());
            if (remaining.isEmpty()) {
                items.delete(item);
                audit.record(authorization.actor(), "knowledge-item", item.getId(), "DELETE", true,
                        "lastRevision=" + revisionId);
            } else {
                if (revision.getId().equals(item.getCurrentPublishedRevisionId())) {
                    // 指针原本指向被删的归档修订：回指到剩余最新已发布修订，无则清空
                    item.setCurrentPublishedRevisionId(remaining.stream()
                            .filter(r -> KnowledgeItemStatus.PUBLISHED.equals(r.getStatus()))
                            .map(KnowledgeItemRevisionEntity::getId)
                            .findFirst().orElse(null));
                }
                item.setStatus(deriveStatus(remaining));
                item.setUpdatedAt(Instant.now());
                items.save(item);
            }
            audit.record(authorization.actor(), "knowledge-item-revision", revisionId, "DELETE", true,
                    item.getId());
        }
    }

    /**
     * FR-22 条目级删除：条目下不存在 PUBLISHED/PENDING_REVIEW 修订时，级联删除全部修订与
     * 挂接数据后条目行随删；存在已发布/待审核修订 409 并说明（发布留痕，须归档或退回）。
     * 每个修订的删除权限与单条删除口径一致（草稿需作者/审核人/ADMIN，归档需审核人/ADMIN）。
     */
    @Transactional
    public void deleteItem(String itemId) {
        KnowledgeItemEntity item = requireItem(itemId);
        synchronized (lockFor(item.getId())) {
            List<KnowledgeItemRevisionEntity> all =
                    revisions.findByItemIdOrderByRevisionNoDesc(itemId);
            List<String> blocking = all.stream()
                    .filter(r -> KnowledgeItemStatus.PUBLISHED.equals(r.getStatus())
                            || KnowledgeItemStatus.PENDING_REVIEW.equals(r.getStatus()))
                    .map(r -> "第" + r.getRevisionNo() + "版(" + r.getStatus() + ")")
                    .toList();
            if (!blocking.isEmpty()) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "条目存在已发布/待审核修订，不可删除: " + String.join("、", blocking));
            }
            for (KnowledgeItemRevisionEntity revision : all) {
                ensureRevisionDeletable(revision);
            }
            for (KnowledgeItemRevisionEntity revision : all) {
                cascadeDeleteRevision(revision);
            }
            revisions.deleteAll(all);
            items.delete(item);
            audit.record(authorization.actor(), "knowledge-item", itemId, "DELETE", true,
                    "revisions=" + all.size());
        }
    }

    /** 删除权限与状态闸门：状态不满足抛 409，无权限记审计后按 404 处理（不泄露存在性）。 */
    private void ensureRevisionDeletable(KnowledgeItemRevisionEntity revision) {
        switch (revision.getStatus()) {
            case KnowledgeItemStatus.PUBLISHED -> throw new DevMindException(ErrorCode.CONFLICT,
                    "已发布修订不可删除，请通过归档下线");
            case KnowledgeItemStatus.PENDING_REVIEW -> throw new DevMindException(ErrorCode.CONFLICT,
                    "待审核修订须先退回为草稿再删除");
            case KnowledgeItemStatus.DRAFT -> {
                if (!itemAuthorization.canEdit(revision) && !itemAuthorization.canReview(revision)) {
                    deny(revision, "DELETE");
                    throw notFound();
                }
            }
            case KnowledgeItemStatus.ARCHIVED -> {
                if (!itemAuthorization.canReview(revision)) {
                    deny(revision, "DELETE");
                    throw notFound();
                }
            }
            default -> throw new DevMindException(ErrorCode.CONFLICT,
                    "未知修订状态: " + revision.getStatus());
        }
    }

    /** 修订级联删除：分类挂接（含 AI 建议行）、适用性、证据、结论授权、双向关系行。 */
    private void cascadeDeleteRevision(KnowledgeItemRevisionEntity revision) {
        String revisionId = revision.getId();
        revisionDomains.deleteByItemRevisionId(revisionId);
        revisionContentTypes.deleteByItemRevisionId(revisionId);
        applicability.deleteByItemRevisionId(revisionId);
        evidences.deleteByItemRevisionId(revisionId);
        itemGrants.deleteByItemRevisionId(revisionId);
        relations.deleteAll(relations
                .findBySourceItemRevisionIdInOrTargetItemRevisionIdInOrderByIdAsc(
                        List.of(revisionId), List.of(revisionId)));
    }

    /** 删除修订后重推条目状态：已发布 > 待审核 > 草稿 > 已归档。 */
    private static String deriveStatus(List<KnowledgeItemRevisionEntity> remaining) {
        if (remaining.stream().anyMatch(r -> KnowledgeItemStatus.PUBLISHED.equals(r.getStatus()))) {
            return KnowledgeItemStatus.PUBLISHED;
        }
        if (remaining.stream().anyMatch(r -> KnowledgeItemStatus.PENDING_REVIEW.equals(r.getStatus()))) {
            return KnowledgeItemStatus.PENDING_REVIEW;
        }
        if (remaining.stream().anyMatch(r -> KnowledgeItemStatus.DRAFT.equals(r.getStatus()))) {
            return KnowledgeItemStatus.DRAFT;
        }
        return KnowledgeItemStatus.ARCHIVED;
    }

    // ---------------- 新草稿 / 关系 ----------------

    public ItemRevisionView createDraftFrom(String revisionId) {
        KnowledgeItemRevisionEntity base = requireRevision(revisionId);
        KnowledgeItemEntity item = requireItem(base.getItemId());
        synchronized (lockFor(item.getId())) {
            boolean allowed = itemAuthorization.isAuthor(base) || itemAuthorization.canReview(base);
            if (!allowed) {
                deny(base, "NEW_DRAFT");
                throw notFound();
            }
            if (!KnowledgeItemStatus.PUBLISHED.equals(base.getStatus())
                    && !KnowledgeItemStatus.ARCHIVED.equals(base.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "仅已发布或已归档修订可创建新草稿");
            }
            int nextNo = item.getLatestRevisionNo() + 1;
            KnowledgeItemRevisionEntity draft = new KnowledgeItemRevisionEntity();
            draft.setId(KnowledgeIds.of("irev"));
            draft.setItemId(item.getId());
            draft.setRevisionNo(nextNo);
            draft.setTitle(base.getTitle());
            draft.setConclusion(base.getConclusion());
            draft.setApplicabilitySummary(base.getApplicabilitySummary());
            draft.setSensitivity(base.getSensitivity());
            draft.setStatus(KnowledgeItemStatus.DRAFT);
            draft.setNeedsVerification(base.isNeedsVerification());
            draft.setUpstreamAnalysisRunId(base.getUpstreamAnalysisRunId());
            draft.setUpstreamInputRevisionIdsJson(base.getUpstreamInputRevisionIdsJson());
            draft.setUpstreamChatId(base.getUpstreamChatId());
            draft.setUpstreamChatSeqsJson(base.getUpstreamChatSeqsJson());
            draft.setCreatedBy(authorization.actor());
            draft.setCreatedAt(Instant.now());
            revisions.save(draft);

            for (KnowledgeItemRevisionDomainEntity row : revisionDomains.findByItemRevisionId(base.getId())) {
                revisionDomains.save(new KnowledgeItemRevisionDomainEntity(draft.getId(), row.getCode(),
                        row.getValueSource(), row.isPrimaryFlag()));
            }
            for (KnowledgeItemRevisionContentTypeEntity row :
                    revisionContentTypes.findByItemRevisionId(base.getId())) {
                revisionContentTypes.save(new KnowledgeItemRevisionContentTypeEntity(draft.getId(),
                        row.getCode(), row.getValueSource(), row.isPrimaryFlag()));
            }
            Map<Long, Long> evidenceIdMap = new HashMap<>();
            for (KnowledgeEvidenceEntity row : evidences.findByItemRevisionIdOrderByIdAsc(base.getId())) {
                KnowledgeEvidenceEntity saved =
                        evidences.save(copyEvidence(row, draft.getId(), authorization.actor()));
                if (row.getId() != null && saved.getId() != null) {
                    evidenceIdMap.put(row.getId(), saved.getId());
                }
            }
            for (KnowledgeItemApplicabilityEntity row :
                    applicability.findByItemRevisionIdOrderByIdAsc(base.getId())) {
                KnowledgeItemApplicabilityEntity copy = copyApplicability(row, draft.getId());
                if (row.getEvidenceId() != null) {
                    copy.setEvidenceId(evidenceIdMap.get(row.getEvidenceId()));
                }
                applicability.save(copy);
            }

            item.setLatestRevisionNo(nextNo);
            item.setStatus(KnowledgeItemStatus.DRAFT);
            item.setUpdatedAt(Instant.now());
            items.save(item);
            audit.record(authorization.actor(), "knowledge-item-revision", draft.getId(), "NEW_DRAFT", true,
                    base.getId());
            return views.revision(draft, true);
        }
    }

    public RelationView proposeRelation(String sourceRevisionId, RelationRequest request) {
        KnowledgeItemRevisionEntity source = requireRevision(sourceRevisionId);
        KnowledgeItemEntity sourceItem = requireItem(source.getItemId());
        synchronized (lockFor(sourceItem.getId())) {
            if (!itemAuthorization.isAuthor(source) && !itemAuthorization.canReview(source)) {
                deny(source, "PROPOSE_RELATION");
                throw notFound();
            }
            if (request.targetItemRevisionId() == null || request.targetItemRevisionId().isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "targetItemRevisionId 不能为空");
            }
            if (sourceRevisionId.equals(request.targetItemRevisionId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "不能与自身建立关系");
            }
            String type = request.type() == null ? "" : request.type().trim().toUpperCase(Locale.ROOT);
            if (!RELATION_TYPES.contains(type)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "type 仅支持 DUPLICATE/SUPPLEMENT/PARALLEL/SUPERSEDE/CONFLICT");
            }
            KnowledgeItemRevisionEntity target = requireRevision(request.targetItemRevisionId());
            if (!itemAuthorization.canRead(target) && !itemAuthorization.canReview(target)) {
                deny(target, "PROPOSE_RELATION_TARGET");
                throw notFound();
            }
            requireEvidenceOf(request.sourceEvidenceId(), sourceRevisionId, "sourceEvidenceId");
            requireEvidenceOf(request.targetEvidenceId(), target.getId(), "targetEvidenceId");

            KnowledgeRelationEntity relation = new KnowledgeRelationEntity();
            relation.setSourceItemRevisionId(sourceRevisionId);
            relation.setTargetItemRevisionId(target.getId());
            relation.setRelationType(type);
            relation.setStatus(KnowledgeRelationEntity.STATUS_PROPOSED);
            relation.setSourceEvidenceId(request.sourceEvidenceId());
            relation.setTargetEvidenceId(request.targetEvidenceId());
            relation.setProposedBy(authorization.actor());
            relation.setCreatedAt(Instant.now());
            relation.setComment(trimToNull(request.comment(), 1000, "关系说明"));
            relations.save(relation);
            audit.record(authorization.actor(), "knowledge-relation", String.valueOf(relation.getId()),
                    "PROPOSE", true, type);
            return views.relation(relation);
        }
    }

    public RelationView reviewRelation(Long relationId, String action, String comment) {
        KnowledgeRelationEntity relation = relations.findById(relationId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "关系不存在"));
        KnowledgeItemRevisionEntity source = requireRevision(relation.getSourceItemRevisionId());
        synchronized (lockFor(source.getItemId())) {
            if (!itemAuthorization.canReview(source)) {
                deny(source, "REVIEW_RELATION");
                throw notFound();
            }
            if (!KnowledgeRelationEntity.STATUS_PROPOSED.equals(relation.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "关系已审核");
            }
            String normalized = action == null ? "" : action.trim().toUpperCase(Locale.ROOT);
            switch (normalized) {
                case "CONFIRM" -> relation.setStatus(KnowledgeRelationEntity.STATUS_CONFIRMED);
                case "REJECT" -> relation.setStatus(KnowledgeRelationEntity.STATUS_REJECTED);
                default -> throw new DevMindException(ErrorCode.BAD_REQUEST, "action 仅支持 CONFIRM/REJECT");
            }
            relation.setConfirmedBy(authorization.actor());
            relation.setConfirmedAt(Instant.now());
            relation.setComment(trimToNull(comment, 1000, "关系说明"));
            relations.save(relation);
            audit.record(authorization.actor(), "knowledge-relation", String.valueOf(relationId),
                    "REVIEW", true, relation.getStatus());
            return views.relation(relation);
        }
    }

    // ---------------- 结论授权 ----------------

    public List<ItemGrantView> grants(String revisionId) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        if (!itemAuthorization.canReview(revision)) {
            deny(revision, "LIST_ITEM_GRANT");
            throw notFound();
        }
        return itemGrants.findByItemRevisionIdOrderByCreatedAtAsc(revisionId).stream()
                .map(views::grant).toList();
    }

    public ItemGrantView addGrant(String revisionId, ItemGrantRequest request) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        synchronized (lockFor(revision.getItemId())) {
            if (!itemAuthorization.canReview(revision)) {
                deny(revision, "ADD_ITEM_GRANT");
                throw notFound();
            }
            if (!KnowledgeItemStatus.PUBLISHED.equals(revision.getStatus())) {
                throw new DevMindException(ErrorCode.CONFLICT, "只有已发布修订可授予结论读取权");
            }
            String subjectType = request.subjectType() == null ? ""
                    : request.subjectType().trim().toUpperCase(Locale.ROOT);
            if (!GRANT_SUBJECT_TYPES.contains(subjectType)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "M0 仅支持 USER/ROLE 主体");
            }
            String subjectId = request.subjectId() == null ? "" : request.subjectId().trim();
            if (subjectId.isEmpty() || subjectId.length() > 128) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "subjectId 不能为空且不超过 128 字符");
            }
            KnowledgeItemGrantEntity existing = itemGrants
                    .findByItemRevisionIdAndSubjectTypeAndSubjectIdAndStatus(revisionId, subjectType,
                            subjectId, KnowledgeItemGrantEntity.STATUS_ACTIVE)
                    .orElse(null);
            if (existing != null) {
                return views.grant(existing);
            }
            KnowledgeItemGrantEntity grant = new KnowledgeItemGrantEntity();
            grant.setItemRevisionId(revisionId);
            grant.setSubjectType(subjectType);
            grant.setSubjectId(subjectId);
            grant.setStatus(KnowledgeItemGrantEntity.STATUS_ACTIVE);
            grant.setGrantedBy(authorization.actor());
            grant.setCreatedAt(Instant.now());
            itemGrants.save(grant);
            audit.record(authorization.actor(), "knowledge-item-revision", revisionId, "GRANT_CONCLUSION", true,
                    subjectType + ":" + subjectId);
            return views.grant(grant);
        }
    }

    public ItemGrantView revokeGrant(String revisionId, Long grantId, String reason) {
        KnowledgeItemRevisionEntity revision = requireRevision(revisionId);
        synchronized (lockFor(revision.getItemId())) {
            if (!itemAuthorization.canReview(revision)) {
                deny(revision, "REVOKE_ITEM_GRANT");
                throw notFound();
            }
            KnowledgeItemGrantEntity grant = itemGrants.findById(grantId)
                    .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "授权记录不存在"));
            if (!revisionId.equals(grant.getItemRevisionId())) {
                throw new DevMindException(ErrorCode.NOT_FOUND, "授权记录不存在");
            }
            if (KnowledgeItemGrantEntity.STATUS_REVOKED.equals(grant.getStatus())) {
                return views.grant(grant);
            }
            grant.setStatus(KnowledgeItemGrantEntity.STATUS_REVOKED);
            grant.setRevokedBy(authorization.actor());
            grant.setRevokedAt(Instant.now());
            grant.setRevokeReason(trimToNull(reason, 500, "撤权原因"));
            itemGrants.save(grant);
            audit.record(authorization.actor(), "knowledge-item-revision", revisionId, "REVOKE_CONCLUSION", true,
                    grant.getSubjectType() + ":" + grant.getSubjectId());
            return views.grant(grant);
        }
    }

    // ---------------- 内部 ----------------

    private ItemDetailView detail(KnowledgeItemEntity item) {
        List<ItemRevisionView> revisionViews = revisions.findByItemIdOrderByRevisionNoDesc(item.getId())
                .stream().map(r -> views.revision(r, itemAuthorization.canReadEvidence(r))).toList();
        return new ItemDetailView(views.item(item), revisionViews);
    }

    private KnowledgeItemEntity requireItem(String itemId) {
        return items.findById(itemId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在"));
    }

    private KnowledgeItemRevisionEntity requireRevision(String revisionId) {
        return revisions.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "知识修订不存在"));
    }

    private void requireEvidenceOf(Long evidenceId, String revisionId, String field) {
        if (evidenceId == null) {
            return;
        }
        KnowledgeEvidenceEntity evidence = evidences.findById(evidenceId)
                .orElseThrow(() -> new DevMindException(ErrorCode.BAD_REQUEST, field + " 对应的证据不存在"));
        if (!revisionId.equals(evidence.getItemRevisionId())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, field + " 不属于对应修订");
        }
    }

    private void validateTitle(String title) {
        if (title == null || title.isBlank() || title.trim().length() > 500) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "标题不能为空且不超过 500 字符");
        }
    }

    private void validateConclusion(String conclusion) {
        if (conclusion == null || conclusion.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "知识结论不能为空");
        }
        if (conclusion.length() > 1_000_000) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "知识结论超过 1000000 字符上限");
        }
    }

    private Classification validateClassification(ItemDraftRequest request) {
        List<String> domainCodes = normalizeCodes(request.businessDomains(), "业务领域");
        List<String> typeCodes = normalizeCodes(request.contentTypes(), "知识内容类型");
        domainCodes.forEach(this::requireDomainCode);
        typeCodes.forEach(this::requireContentTypeCode);
        String primaryDomain = trimToNull(request.primaryBusinessDomain(), 64, "主业务领域");
        if (primaryDomain != null) {
            primaryDomain = primaryDomain.toUpperCase(Locale.ROOT);
            requireDomainCode(primaryDomain);
            if (!domainCodes.contains(primaryDomain)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "主业务领域必须包含在业务领域列表中");
            }
        }
        String primaryType = trimToNull(request.primaryContentType(), 64, "主知识内容类型");
        if (primaryType != null) {
            primaryType = primaryType.toUpperCase(Locale.ROOT);
            requireContentTypeCode(primaryType);
            if (!typeCodes.contains(primaryType)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "主知识内容类型必须包含在类型列表中");
            }
        }
        return new Classification(domainCodes, primaryDomain, typeCodes, primaryType);
    }

    private List<String> normalizeCodes(List<String> codes, String label) {
        if (codes == null || codes.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> deduped = new LinkedHashSet<>();
        for (String code : codes) {
            if (code == null || code.isBlank()) {
                continue;
            }
            deduped.add(code.trim().toUpperCase(Locale.ROOT));
        }
        if (deduped.size() > 20) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, label + "最多 20 个");
        }
        return List.copyOf(deduped);
    }

    private void requireDomainCode(String code) {
        boolean ok = domains.findById(code)
                .map(d -> KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(d.getStatus()))
                .orElse(false);
        if (!ok) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "未知或已停用的业务领域: " + code);
        }
    }

    private void requireContentTypeCode(String code) {
        boolean ok = contentTypes.findById(code)
                .map(c -> KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(c.getStatus()))
                .orElse(false);
        if (!ok) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "未知或已停用的知识内容类型: " + code);
        }
    }

    private List<NormalizedEvidence> normalizeEvidence(List<EvidenceInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<NormalizedEvidence> out = new ArrayList<>();
        for (EvidenceInput input : inputs) {
            if (input == null || input.materialRevisionId() == null
                    || input.materialRevisionId().isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "证据必须关联资料修订");
            }
            String type = input.locatorType() == null ? ""
                    : input.locatorType().trim().toUpperCase(Locale.ROOT);
            if (!LOCATOR_TYPES.contains(type)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "evidence.locatorType 仅支持 SECTION/PAGE/CELL/LINE");
            }
            String locator = trimToNull(input.locator(), 256, "证据定位");
            if (locator == null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "证据定位不能为空");
            }
            KnowledgeMaterialRevisionEntity materialRevision =
                    materialRevisions.findById(input.materialRevisionId().trim()).orElse(null);
            boolean readable;
            try {
                readable = materialRevision != null && authorization.canReadRevision(materialRevision.getId());
            } catch (RuntimeException e) {
                readable = false;
            }
            if (!readable) {
                throw new DevMindException(ErrorCode.NOT_FOUND, "证据资料修订不存在或无权访问");
            }
            out.add(new NormalizedEvidence(materialRevision.getId(), type, locator,
                    trimToNull(input.quote(), 100_000, "证据引文")));
        }
        return out;
    }

    private List<NormalizedApplicability> normalizeApplicability(List<ApplicabilityInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return List.of();
        }
        List<NormalizedApplicability> out = new ArrayList<>();
        for (ApplicabilityInput input : inputs) {
            if (input == null) {
                continue;
            }
            String dimension = input.dimension() == null ? ""
                    : input.dimension().trim().toUpperCase(Locale.ROOT);
            if (!DIMENSIONS.contains(dimension)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "未知适用性维度: " + input.dimension());
            }
            String operator = input.operator() == null ? ""
                    : input.operator().trim().toUpperCase(Locale.ROOT);
            if (!OPERATORS.contains(operator)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "适用性操作符仅支持 EQ/IN/RANGE/ALL/UNKNOWN");
            }
            String value = trimToNull(input.value(), 1000, "适用性取值");
            String start = trimToNull(input.startValue(), 255, "适用性起始值");
            String end = trimToNull(input.endValue(), 255, "适用性结束值");
            switch (operator) {
                case KnowledgeItemApplicabilityEntity.OP_EQ,
                     KnowledgeItemApplicabilityEntity.OP_IN -> {
                    if (value == null) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, dimension + " 的取值不能为空");
                    }
                    start = null;
                    end = null;
                }
                case KnowledgeItemApplicabilityEntity.OP_RANGE -> {
                    if (start == null || end == null) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, dimension + " 的版本范围起止值不能为空");
                    }
                    value = null;
                }
                default -> {
                    value = null;
                    start = null;
                    end = null;
                }
            }
            out.add(new NormalizedApplicability(dimension, operator, value, start, end,
                    trimToNull(input.unit(), 32, "适用性单位"), Boolean.TRUE.equals(input.confirmed())));
        }
        return out;
    }

    private void saveClassification(String revisionId, Classification classification) {
        for (String code : classification.domains()) {
            revisionDomains.save(new KnowledgeItemRevisionDomainEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED, code.equals(classification.primaryDomain())));
        }
        for (String code : classification.contentTypes()) {
            revisionContentTypes.save(new KnowledgeItemRevisionContentTypeEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED, code.equals(classification.primaryType())));
        }
    }

    private void replaceClassification(String revisionId, Classification classification) {
        revisionDomains.deleteByItemRevisionId(revisionId);
        revisionContentTypes.deleteByItemRevisionId(revisionId);
        // 派生 delete 是「先查再删」，Hibernate 同批 flush 会先插后删 → 撞唯一键；
        // 先 flush 把删除落库，再插入新分类行。
        revisionDomains.flush();
        saveClassification(revisionId, classification);
    }

    /**
     * FR-15 AI 分类建议落草稿：只写 {@code value_source=SUGGESTED}，与人工确认值分列保存；
     * 未知/停用字典项、与已有行重复的 code 直接忽略（模型建议不能污染分类表）。
     */
    private void saveSuggestedClassification(String revisionId, List<String> domainCodes,
                                             List<String> typeCodes) {
        List<String> requestedDomains = suggestionCodes(domainCodes);
        List<String> requestedTypes = suggestionCodes(typeCodes);
        if (requestedDomains.isEmpty() && requestedTypes.isEmpty()) {
            return;
        }
        Set<String> existingDomains = new LinkedHashSet<>();
        boolean domainPrimaryTaken = false;
        for (KnowledgeItemRevisionDomainEntity row : revisionDomains.findByItemRevisionId(revisionId)) {
            existingDomains.add(row.getCode());
            domainPrimaryTaken |= row.isPrimaryFlag();
        }
        int domainsWritten = 0;
        for (String code : requestedDomains) {
            if (existingDomains.contains(code) || !activeDomain(code)) {
                continue;
            }
            revisionDomains.save(new KnowledgeItemRevisionDomainEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED, !domainPrimaryTaken && domainsWritten == 0));
            domainsWritten++;
        }

        Set<String> existingTypes = new LinkedHashSet<>();
        boolean typePrimaryTaken = false;
        for (KnowledgeItemRevisionContentTypeEntity row : revisionContentTypes.findByItemRevisionId(revisionId)) {
            existingTypes.add(row.getCode());
            typePrimaryTaken |= row.isPrimaryFlag();
        }
        int typesWritten = 0;
        for (String code : requestedTypes) {
            if (existingTypes.contains(code) || !activeContentType(code)) {
                continue;
            }
            revisionContentTypes.save(new KnowledgeItemRevisionContentTypeEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED, !typePrimaryTaken && typesWritten == 0));
            typesWritten++;
        }
    }

    private static List<String> suggestionCodes(List<String> codes) {
        if (codes == null || codes.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> deduped = new LinkedHashSet<>();
        for (String code : codes) {
            if (code != null && !code.isBlank()) {
                deduped.add(code.trim().toUpperCase(Locale.ROOT));
                if (deduped.size() == 20) {
                    break;
                }
            }
        }
        return List.copyOf(deduped);
    }

    private boolean activeDomain(String code) {
        return domains.findById(code)
                .map(d -> KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(d.getStatus()))
                .orElse(false);
    }

    private boolean activeContentType(String code) {
        return contentTypes.findById(code)
                .map(c -> KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(c.getStatus()))
                .orElse(false);
    }

    private boolean needsVerification(ItemDraftRequest request, List<NormalizedEvidence> evidence) {
        return request.needsVerification() != null ? request.needsVerification() : evidence.isEmpty();
    }

    /** 上游授权输入修订清单：去重、限定数量后存 JSON；空表存 null（历史草稿不变化）。 */
    private String upstreamInputRevisionIdsJson(List<String> revisionIds) {
        if (revisionIds == null || revisionIds.isEmpty()) {
            return null;
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String id : revisionIds) {
            if (id != null && !id.isBlank()) {
                String trimmed = id.trim();
                if (trimmed.length() > 32) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "上游输入修订 ID 超过 32 字符上限");
                }
                unique.add(trimmed);
            }
        }
        if (unique.isEmpty()) {
            return null;
        }
        if (unique.size() > 10) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "上游输入修订最多 10 份");
        }
        return mapper.writeValueAsString(List.copyOf(unique));
    }

    /** FR-20 对话溯源：所选消息 seq 去重排序后存 JSON 数组；空表存 null。 */
    private String upstreamChatSeqsJson(List<Long> seqs) {
        if (seqs == null || seqs.isEmpty()) {
            return null;
        }
        TreeSet<Long> unique = new TreeSet<>();
        for (Long seq : seqs) {
            if (seq == null || seq < 0) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "对话消息序号必须为非负整数");
            }
            unique.add(seq);
        }
        if (unique.isEmpty()) {
            return null;
        }
        if (unique.size() > 200) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "所选对话消息最多 200 条");
        }
        return mapper.writeValueAsString(List.copyOf(unique));
    }

    private void saveEvidence(String revisionId, List<NormalizedEvidence> rows, String actor, Instant now) {
        for (NormalizedEvidence row : rows) {
            KnowledgeEvidenceEntity evidence = new KnowledgeEvidenceEntity();
            evidence.setItemRevisionId(revisionId);
            evidence.setMaterialRevisionId(row.materialRevisionId());
            evidence.setLocatorType(row.locatorType());
            evidence.setLocator(row.locator());
            evidence.setQuote(row.quote());
            evidence.setCreatedBy(actor);
            evidence.setCreatedAt(now);
            evidences.save(evidence);
        }
    }

    private void saveApplicability(String revisionId, List<NormalizedApplicability> rows,
                                   String actor, Instant now) {
        for (NormalizedApplicability row : rows) {
            KnowledgeItemApplicabilityEntity entity = new KnowledgeItemApplicabilityEntity();
            entity.setItemRevisionId(revisionId);
            entity.setDimension(row.dimension());
            entity.setOperator(row.operator());
            entity.setValue(row.value());
            entity.setStartValue(row.startValue());
            entity.setEndValue(row.endValue());
            entity.setUnit(row.unit());
            entity.setConfirmed(row.confirmed());
            if (row.confirmed()) {
                entity.setConfirmedBy(actor);
                entity.setConfirmedAt(now);
            }
            applicability.save(entity);
        }
    }

    private KnowledgeEvidenceEntity copyEvidence(KnowledgeEvidenceEntity row, String revisionId, String actor) {
        KnowledgeEvidenceEntity copy = new KnowledgeEvidenceEntity();
        copy.setItemRevisionId(revisionId);
        copy.setMaterialRevisionId(row.getMaterialRevisionId());
        copy.setArtifactId(row.getArtifactId());
        copy.setLocatorType(row.getLocatorType());
        copy.setLocator(row.getLocator());
        copy.setQuote(row.getQuote());
        copy.setCreatedBy(actor);
        copy.setCreatedAt(Instant.now());
        return copy;
    }

    private KnowledgeItemApplicabilityEntity copyApplicability(KnowledgeItemApplicabilityEntity row,
                                                               String revisionId) {
        KnowledgeItemApplicabilityEntity copy = new KnowledgeItemApplicabilityEntity();
        copy.setItemRevisionId(revisionId);
        copy.setDimension(row.getDimension());
        copy.setOperator(row.getOperator());
        copy.setValue(row.getValue());
        copy.setStartValue(row.getStartValue());
        copy.setEndValue(row.getEndValue());
        copy.setUnit(row.getUnit());
        copy.setEvidenceId(row.getEvidenceId());
        copy.setConfirmed(row.isConfirmed());
        copy.setConfirmedBy(row.getConfirmedBy());
        copy.setConfirmedAt(row.getConfirmedAt());
        return copy;
    }

    private boolean isConfirmedVersion(KnowledgeItemApplicabilityEntity row) {
        if (!"VERSION".equals(row.getDimension()) || !row.isConfirmed()) {
            return false;
        }
        if (KnowledgeItemApplicabilityEntity.OP_RANGE.equals(row.getOperator())) {
            return row.getStartValue() != null && row.getEndValue() != null;
        }
        return (KnowledgeItemApplicabilityEntity.OP_EQ.equals(row.getOperator())
                || KnowledgeItemApplicabilityEntity.OP_IN.equals(row.getOperator()))
                && row.getValue() != null && !row.getValue().isBlank();
    }

    private String primaryCode(List<CodeRow> rows) {
        return rows.stream()
                .filter(r -> r.primary() && KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(r.valueSource()))
                .map(CodeRow::code)
                .findFirst().orElse(null);
    }

    /** 敏感级取证据资料最高值；无证据按最严 RESTRICTED。 */
    private String sensitivity(List<NormalizedEvidence> evidence) {
        int rank = -1;
        for (NormalizedEvidence e : evidence) {
            KnowledgeMaterialRevisionEntity revision = materialRevisions.findById(e.materialRevisionId())
                    .orElse(null);
            if (revision == null) {
                continue;
            }
            KnowledgeMaterialEntity material = materials.findById(revision.getMaterialId()).orElse(null);
            if (material == null) {
                continue;
            }
            int r = SENSITIVITY_RANK.indexOf(material.getSensitivity());
            rank = Math.max(rank, r);
        }
        return rank < 0 ? KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED : SENSITIVITY_RANK.get(rank);
    }

    private String scopeSnapshot(List<KnowledgeEvidenceEntity> evidence) {
        ObjectNode root = mapper.createObjectNode();
        int rank = -1;
        ArrayNode rows = root.putArray("materials");
        for (KnowledgeEvidenceEntity e : evidence) {
            KnowledgeMaterialRevisionEntity revision =
                    materialRevisions.findById(e.getMaterialRevisionId()).orElse(null);
            if (revision == null) {
                continue;
            }
            KnowledgeMaterialEntity material = materials.findById(revision.getMaterialId()).orElse(null);
            if (material == null) {
                continue;
            }
            rank = Math.max(rank, SENSITIVITY_RANK.indexOf(material.getSensitivity()));
            ObjectNode row = rows.addObject();
            row.put("materialId", material.getId());
            row.put("revisionId", revision.getId());
            row.put("accessMode", material.getAccessMode());
            if (material.getProjectId() == null) {
                row.putNull("projectId");
            } else {
                row.put("projectId", material.getProjectId());
            }
        }
        root.put("sensitivity", rank < 0 ? KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED
                : SENSITIVITY_RANK.get(rank));
        root.put("evidenceCount", evidence.size());
        return mapper.writeValueAsString(root);
    }

    private static String trimToNull(String value, int max, String label) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > max) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, label + "超过 " + max + " 字符上限");
        }
        return trimmed;
    }

    private Object lockFor(String key) {
        return locks[(key == null ? 0 : key.hashCode()) & (locks.length - 1)];
    }

    private void deny(KnowledgeItemRevisionEntity revision, String action) {
        audit.record(authorization.actor(), "knowledge-item-revision", revision.getId(), action, false,
                "ACL_DENY");
    }

    private DevMindException notFound() {
        return new DevMindException(ErrorCode.NOT_FOUND, "知识修订不存在或无权访问");
    }

    private record NormalizedEvidence(String materialRevisionId, String locatorType, String locator,
                                      String quote) {
    }

    private record NormalizedApplicability(String dimension, String operator, String value,
                                           String startValue, String endValue, String unit,
                                           boolean confirmed) {
    }

    private record Classification(List<String> domains, String primaryDomain,
                                  List<String> contentTypes, String primaryType) {
    }

    private record CodeRow(String code, String valueSource, boolean primary) {
    }
}
