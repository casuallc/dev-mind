package com.devmind.knowledge.service;

import com.devmind.common.attachment.AttachmentContentResolver;
import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.common.attachment.ManagedAttachmentContentResolver;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.KnowledgeViews.AnomalyView;
import com.devmind.knowledge.dto.KnowledgeViews.ArtifactView;
import com.devmind.knowledge.dto.KnowledgeViews.ClassificationView;
import com.devmind.knowledge.dto.KnowledgeViews.ClassificationsView;
import com.devmind.knowledge.dto.KnowledgeViews.GrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemGrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemView;
import com.devmind.knowledge.dto.KnowledgeViews.MaterialDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.MaterialView;
import com.devmind.knowledge.dto.KnowledgeViews.OutlineView;
import com.devmind.knowledge.dto.KnowledgeViews.ParseRunView;
import com.devmind.knowledge.dto.KnowledgeViews.RelationView;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.dto.KnowledgeViews.RevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.SearchHitView;
import com.devmind.knowledge.dto.KnowledgeViews.SearchResultView;
import com.devmind.knowledge.dto.KnowledgeViews.SectionRefView;
import com.devmind.knowledge.dto.KnowledgeViews.SectionView;
import com.devmind.knowledge.dto.KnowledgeViews.SubmissionView;
import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeIngestAnomalyEntity;
import com.devmind.knowledge.model.KnowledgeItemEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeItemStatus;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeIngestAnomalyRepository;
import com.devmind.knowledge.repo.KnowledgeItemGrantRepository;
import com.devmind.knowledge.repo.KnowledgeItemRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialGrantRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeRelationRepository;
import com.devmind.knowledge.repo.KnowledgeSubmissionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * CAP-119 唯一读取入口：所有资料/修订/原件/正文/检索/授权/异常查询都经此做 ACL 与审计，
 * 未授权统一返回 404（不泄露存在性）。原件读取只走 ManagedAttachmentContentResolver，
 * 上下文必须是具体资料修订，通用解析器不得绕行。
 */
@Service
public class KnowledgeAccessGateway {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAccessGateway.class);
    private static final Set<String> SUBJECT_TYPES = Set.of(
            KnowledgeMaterialGrantEntity.SUBJECT_USER,
            KnowledgeMaterialGrantEntity.SUBJECT_DEPT,
            KnowledgeMaterialGrantEntity.SUBJECT_ROLE,
            KnowledgeMaterialGrantEntity.SUBJECT_PROJECT);
    private static final Set<String> PERMISSIONS = Set.of(
            KnowledgeMaterialGrantEntity.PERMISSION_READ,
            KnowledgeMaterialGrantEntity.PERMISSION_REVIEW,
            KnowledgeMaterialGrantEntity.PERMISSION_MANAGE);

    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeSubmissionRepository submissions;
    private final KnowledgeMaterialGrantRepository grants;
    private final KnowledgeIngestAnomalyRepository anomalies;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgeArtifactService artifacts;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeAuditService audit;
    private final KnowledgeViewAssembler views;
    private final KnowledgeItemRepository itemRepo;
    private final KnowledgeItemRevisionRepository itemRevisionRepo;
    private final KnowledgeItemGrantRepository itemGrantRepo;
    private final KnowledgeRelationRepository relationRepo;
    private final KnowledgeItemAuthorizationService itemAuthorization;
    private final KnowledgeItemViewAssembler itemViews;
    private final ObjectProvider<ManagedAttachmentContentResolver> managedResolver;
    private final KnowledgeProperties props;
    private final ObjectMapper mapper;

    public KnowledgeAccessGateway(KnowledgeMaterialRepository materials,
                                  KnowledgeMaterialRevisionRepository revisions,
                                  KnowledgeSubmissionRepository submissions,
                                  KnowledgeMaterialGrantRepository grants,
                                  KnowledgeIngestAnomalyRepository anomalies,
                                  KnowledgeBusinessDomainRepository domains,
                                  KnowledgeContentTypeRepository contentTypes,
                                  KnowledgeArtifactService artifacts,
                                  KnowledgeAuthorizationService authorization,
                                  KnowledgeAuditService audit,
                                  KnowledgeViewAssembler views,
                                  KnowledgeItemRepository itemRepo,
                                  KnowledgeItemRevisionRepository itemRevisionRepo,
                                  KnowledgeItemGrantRepository itemGrantRepo,
                                  KnowledgeRelationRepository relationRepo,
                                  KnowledgeItemAuthorizationService itemAuthorization,
                                  KnowledgeItemViewAssembler itemViews,
                                  ObjectProvider<ManagedAttachmentContentResolver> managedResolver,
                                  KnowledgeProperties props,
                                  ObjectMapper mapper) {
        this.materials = materials;
        this.revisions = revisions;
        this.submissions = submissions;
        this.grants = grants;
        this.anomalies = anomalies;
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.artifacts = artifacts;
        this.authorization = authorization;
        this.audit = audit;
        this.views = views;
        this.itemRepo = itemRepo;
        this.itemRevisionRepo = itemRevisionRepo;
        this.itemGrantRepo = itemGrantRepo;
        this.relationRepo = relationRepo;
        this.itemAuthorization = itemAuthorization;
        this.itemViews = itemViews;
        this.managedResolver = managedResolver;
        this.props = props;
        this.mapper = mapper;
    }

    // ---------------- 字典 / 检索 ----------------

    public ClassificationsView classifications() {
        List<ClassificationView> domainViews = domains.findAllByOrderBySortNoAsc().stream()
                .filter(d -> KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(d.getStatus()))
                .map(d -> new ClassificationView(d.getCode(), d.getName())).toList();
        List<ClassificationView> typeViews = contentTypes.findAllByOrderBySortNoAsc().stream()
                .filter(c -> KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(c.getStatus()))
                .map(c -> new ClassificationView(c.getCode(), c.getName())).toList();
        return new ClassificationsView(domainViews, typeViews);
    }

    public List<MaterialView> materials(String status, Integer size) {
        String normalized = status == null || status.isBlank()
                ? KnowledgeMaterialEntity.STATUS_ACTIVE : status.trim().toUpperCase(Locale.ROOT);
        int limit = limit(size);
        List<MaterialView> out = new ArrayList<>();
        for (KnowledgeMaterialEntity m : materials.findByStatusOrderByUpdatedAtDesc(normalized)) {
            if (authorization.canReadMaterial(m)) {
                out.add(views.material(m));
                if (out.size() >= limit) {
                    break;
                }
            }
        }
        return out;
    }

    public MaterialDetailView material(String materialId) {
        KnowledgeMaterialEntity material = requireReadableMaterial(materialId);
        List<RevisionView> revisionViews = revisions.findByMaterialIdOrderByRevisionNoDesc(materialId)
                .stream().map(views::revision).toList();
        return new MaterialDetailView(views.material(material), revisionViews);
    }

    public RevisionView revision(String revisionId) {
        return views.revision(requireReadableRevision(revisionId));
    }

    // ---------------- 知识条目（FR-05） ----------------

    public List<ItemView> items(String status, String domain, String contentType, Integer size) {
        String statusFilter = status == null || status.isBlank()
                ? null : status.trim().toUpperCase(Locale.ROOT);
        String domainFilter = domain == null || domain.isBlank()
                ? null : domain.trim().toUpperCase(Locale.ROOT);
        String typeFilter = contentType == null || contentType.isBlank()
                ? null : contentType.trim().toUpperCase(Locale.ROOT);
        int limit = limit(size);
        List<KnowledgeItemEntity> list = statusFilter == null
                ? itemRepo.findAllByOrderByUpdatedAtDesc()
                : itemRepo.findByStatusOrderByUpdatedAtDesc(statusFilter);
        List<ItemView> out = new ArrayList<>();
        for (KnowledgeItemEntity item : list) {
            if (domainFilter != null && !domainFilter.equals(item.getPrimaryDomainCode())) {
                continue;
            }
            if (typeFilter != null && !typeFilter.equals(item.getPrimaryContentTypeCode())) {
                continue;
            }
            KnowledgeItemRevisionEntity representative = readableRepresentative(item);
            if (representative == null) {
                continue;
            }
            out.add(itemViews.item(item, representative));
            if (out.size() >= limit) {
                break;
            }
        }
        audit.record(authorization.actor(), "knowledge-item", "-", "LIST", true, statusFilter);
        return out;
    }

    public ItemDetailView item(String itemId) {
        KnowledgeItemEntity item = itemRepo.findById(itemId).orElse(null);
        if (item == null) {
            deny("knowledge-item", itemId, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在或无权访问");
        }
        KnowledgeItemRevisionEntity representative = null;
        List<ItemRevisionView> readable = new ArrayList<>();
        for (KnowledgeItemRevisionEntity revision :
                itemRevisionRepo.findByItemIdOrderByRevisionNoDesc(itemId)) {
            if (!itemAuthorization.canRead(revision)) {
                continue;
            }
            if (representative == null) {
                representative = revision;
            }
            readable.add(itemViews.revision(revision, itemAuthorization.canReadEvidence(revision)));
        }
        if (representative == null) {
            deny("knowledge-item", itemId, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在或无权访问");
        }
        audit.record(authorization.actor(), "knowledge-item", itemId, "VIEW", true, null);
        return new ItemDetailView(itemViews.item(item, representative), readable);
    }

    public List<ItemRevisionView> itemRevisions(String itemId) {
        if (!itemRepo.existsById(itemId)) {
            deny("knowledge-item", itemId, "LIST_REVISION");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在或无权访问");
        }
        List<ItemRevisionView> out = new ArrayList<>();
        for (KnowledgeItemRevisionEntity revision :
                itemRevisionRepo.findByItemIdOrderByRevisionNoDesc(itemId)) {
            if (!itemAuthorization.canRead(revision)) {
                continue;
            }
            out.add(itemViews.revision(revision, itemAuthorization.canReadEvidence(revision)));
        }
        if (out.isEmpty()) {
            deny("knowledge-item", itemId, "LIST_REVISION");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在或无权访问");
        }
        audit.record(authorization.actor(), "knowledge-item", itemId, "LIST_REVISION", true, null);
        return out;
    }

    public ItemRevisionView itemRevision(String revisionId) {
        KnowledgeItemRevisionEntity revision = itemRevisionRepo.findById(revisionId).orElse(null);
        if (revision == null || !itemAuthorization.canRead(revision)) {
            deny("item-revision", revisionId, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识修订不存在或无权访问");
        }
        audit.record(authorization.actor(), "item-revision", revisionId, "VIEW", true, null);
        return itemViews.revision(revision, itemAuthorization.canReadEvidence(revision));
    }

    public List<RelationView> itemRelations(String itemId) {
        List<KnowledgeItemRevisionEntity> ownRevisions =
                itemRevisionRepo.findByItemIdOrderByRevisionNoDesc(itemId);
        if (ownRevisions.isEmpty()) {
            deny("knowledge-item", itemId, "LIST_RELATION");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识条目不存在或无权访问");
        }
        List<String> ids = ownRevisions.stream().map(KnowledgeItemRevisionEntity::getId).toList();
        List<RelationView> out = new ArrayList<>();
        for (var relation : relationRepo
                .findBySourceItemRevisionIdInOrTargetItemRevisionIdInOrderByIdAsc(ids, ids)) {
            KnowledgeItemRevisionEntity source =
                    itemRevisionRepo.findById(relation.getSourceItemRevisionId()).orElse(null);
            KnowledgeItemRevisionEntity target =
                    itemRevisionRepo.findById(relation.getTargetItemRevisionId()).orElse(null);
            if (source == null || target == null
                    || !itemAuthorization.canRead(source) || !itemAuthorization.canRead(target)) {
                continue;
            }
            out.add(itemViews.relation(relation));
        }
        audit.record(authorization.actor(), "knowledge-item", itemId, "LIST_RELATION", true, null);
        return out;
    }

    public List<ItemGrantView> itemGrants(String revisionId) {
        KnowledgeItemRevisionEntity revision = itemRevisionRepo.findById(revisionId).orElse(null);
        if (revision == null || !itemAuthorization.canReview(revision)) {
            deny("item-revision", revisionId, "LIST_GRANT");
            throw new DevMindException(ErrorCode.NOT_FOUND, "知识修订不存在或无权访问");
        }
        return itemGrantRepo.findByItemRevisionIdOrderByCreatedAtAsc(revisionId).stream()
                .map(itemViews::grant).toList();
    }

    public List<ArtifactView> artifactList(String revisionId) {
        KnowledgeMaterialRevisionEntity revision = requireReadableRevision(revisionId);
        return artifacts.list(revision.getId()).stream().map(views::artifact).toList();
    }

    public OutlineView outline(String revisionId) {
        requireReadableRevision(revisionId);
        KnowledgeArtifactEntity artifact = readableArtifact(revisionId);
        List<SectionRefView> sections = new ArrayList<>();
        try {
            JsonNode arr = mapper.readTree(artifact.getOutlineJson());
            if (arr.isArray()) {
                for (JsonNode n : arr) {
                    sections.add(new SectionRefView(text(n, "ref"), text(n, "label"), text(n, "kind"),
                            integer(n, "start"), integer(n, "end")));
                }
            }
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "知识正文目录损坏，无法读取");
        }
        audit.record(authorization.actor(), "material-revision", revisionId, "READ_OUTLINE", true, null);
        return new OutlineView(revisionId, artifact.getId(), artifact.getStatus(), sections);
    }

    /** 按章节分页读取正文；不做静默截断，超限时返回 nextOffset。 */
    public SectionView section(String revisionId, String sectionRef, Integer offset, Integer limit) {
        KnowledgeMaterialRevisionEntity revision = requireReadableRevision(revisionId);
        KnowledgeArtifactEntity artifact = readableArtifact(revision.getId());
        JsonNode outline = parseOutline(artifact);
        JsonNode target = null;
        for (JsonNode n : outline) {
            if (sectionRef != null && sectionRef.equals(text(n, "ref"))) {
                target = n;
                break;
            }
        }
        if (target == null) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "章节不存在: " + sectionRef);
        }
        String body = artifact.getBody() == null ? "" : artifact.getBody();
        int start = Math.max(0, Math.min(integer(target, "start"), body.length()));
        int end = Math.max(start, Math.min(integer(target, "end"), body.length()));
        int total = end - start;
        int from = offset == null ? 0 : offset;
        if (from < 0 || from > total) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "offset 超出章节正文范围");
        }
        int maxChars = props.getMaxSectionChars();
        int want = limit == null ? maxChars : limit;
        if (want <= 0) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "limit 必须大于 0");
        }
        int take = Math.min(want, maxChars);
        int to = Math.min(end, start + from + take);
        String chunk = body.substring(start + from, to);
        boolean truncated = to < end;
        Integer nextOffset = truncated ? from + chunk.length() : null;
        audit.record(authorization.actor(), "material-revision", revisionId, "READ_SECTION", true,
                sectionRef);
        return new SectionView(revisionId, artifact.getId(), sectionRef, text(target, "label"),
                text(target, "kind"), start, end, from, chunk, chunk.length(), total, truncated, nextOffset);
    }

    /** 标题/标签/收集快照/正文的基础检索，只返回当前用户可读的资料。 */
    public SearchResultView search(String keyword, Integer size) {
        if (keyword == null || keyword.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "检索关键词不能为空");
        }
        String kw = keyword.trim();
        if (kw.length() > 200) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "检索关键词超过 200 字符上限");
        }
        String needle = kw.toLowerCase(Locale.ROOT);
        int limit = limit(size);
        List<SearchHitView> hits = new ArrayList<>();
        boolean limited = false;
        for (KnowledgeMaterialEntity m : materials.findByStatusOrderByUpdatedAtDesc(
                KnowledgeMaterialEntity.STATUS_ACTIVE)) {
            if (!authorization.canReadMaterial(m)) {
                continue;
            }
            KnowledgeMaterialRevisionEntity revision =
                    revisions.findFirstByMaterialIdOrderByRevisionNoDesc(m.getId()).orElse(null);
            if (revision == null) {
                continue;
            }
            KnowledgeArtifactEntity artifact = artifacts.latestReadable(revision.getId()).orElse(null);
            String matched = matchField(revision, artifact, needle);
            if (matched == null) {
                continue;
            }
            if (hits.size() >= limit) {
                limited = true;
                break;
            }
            RevisionView revisionView = views.revision(revision);
            hits.add(new SearchHitView("MATERIAL", m.getId(), revision.getId(), null, null,
                    revision.getTitle(), m.getSourceRecordId(), snippet(matched, needle),
                    revision.getSourceLocation(), revision.getParseStatus(),
                    revisionView.businessDomains(), revisionView.contentTypes()));
        }
        if (hits.size() >= limit) {
            limited = true;
        } else {
            for (KnowledgeItemEntity item : itemRepo.findAllByOrderByUpdatedAtDesc()) {
                if (!KnowledgeItemStatus.PUBLISHED.equals(item.getStatus())
                        || item.getCurrentPublishedRevisionId() == null) {
                    continue;
                }
                KnowledgeItemRevisionEntity revision = itemRevisionRepo
                        .findById(item.getCurrentPublishedRevisionId()).orElse(null);
                if (revision == null
                        || !KnowledgeItemStatus.PUBLISHED.equals(revision.getStatus())
                        || !itemAuthorization.canRead(revision)) {
                    continue;
                }
                String matched = firstContaining(needle, revision.getTitle(), revision.getConclusion(),
                        revision.getApplicabilitySummary());
                if (matched == null) {
                    continue;
                }
                if (hits.size() >= limit) {
                    limited = true;
                    break;
                }
                ItemRevisionView revisionView = itemViews.revision(revision, false);
                hits.add(new SearchHitView("ITEM", null, null, item.getId(), revision.getId(),
                        revision.getTitle(), null, snippet(matched, needle), null, null,
                        revisionView.businessDomains(), revisionView.contentTypes()));
            }
        }
        audit.record(authorization.actor(), "knowledge", "-", "SEARCH", true, kw);
        return new SearchResultView(kw, hits, hits.size(), limited);
    }

    // ---------------- 原件 / 解析重试 ----------------

    public OriginalFile original(String revisionId) {
        KnowledgeMaterialRevisionEntity revision = requireReadableRevision(revisionId);
        if (revision.getAttachmentId() == null || revision.getAttachmentId().isBlank()) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "该修订没有文件原件");
        }
        ManagedAttachmentContentResolver resolver = managedResolver.getIfAvailable();
        if (resolver == null) {
            throw new DevMindException(ErrorCode.INTERNAL, "托管附件读取器未装配");
        }
        AttachmentReadContext context = new AttachmentReadContext(
                authorization.actor(), KnowledgeAttachmentGuard.REFERENCE_REVISION, revisionId);
        Optional<AttachmentContentResolver.ResolvedAttachment> resolved =
                resolver.resolve(revision.getAttachmentId(), context);
        if (resolved.isEmpty()) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "原件不存在或无权读取");
        }
        AttachmentContentResolver.ResolvedAttachment file = resolved.get();
        audit.record(authorization.actor(), "material-revision", revisionId, "READ_ORIGINAL", true, null);
        return new OriginalFile(file.bytes(), file.contentType(), file.originalName());
    }

    /** 手工重试解析：不改变修订摘要，新增解析尝试。 */
    public ParseRunView retryParse(String revisionId) {
        KnowledgeMaterialRevisionEntity revision = requireReadableRevision(revisionId);
        KnowledgeMaterialEntity material = materials.findById(revision.getMaterialId()).orElse(null);
        if (!authorization.canManageMaterial(material)) {
            deny("material-revision", revisionId, "RETRY_PARSE");
            throw new DevMindException(ErrorCode.NOT_FOUND, "资料修订不存在或无权访问");
        }
        byte[] bytes;
        if (revision.getAttachmentId() != null && !revision.getAttachmentId().isBlank()) {
            ManagedAttachmentContentResolver resolver = managedResolver.getIfAvailable();
            if (resolver == null) {
                throw new DevMindException(ErrorCode.INTERNAL, "托管附件读取器未装配");
            }
            AttachmentReadContext context = new AttachmentReadContext(
                    authorization.actor(), KnowledgeAttachmentGuard.REFERENCE_REVISION, revisionId);
            Optional<AttachmentContentResolver.ResolvedAttachment> resolved =
                    resolver.resolve(revision.getAttachmentId(), context);
            if (resolved.isEmpty()) {
                throw new DevMindException(ErrorCode.NOT_FOUND, "原件不存在或无权读取");
            }
            bytes = resolved.get().bytes();
        } else if (revision.getContentSnapshot() != null) {
            bytes = revision.getContentSnapshot().getBytes(StandardCharsets.UTF_8);
        } else {
            throw new DevMindException(ErrorCode.CONFLICT, "修订无可解析内容");
        }
        KnowledgeArtifactEntity artifact = artifacts.parse(revision, bytes);
        audit.record(authorization.actor(), "material-revision", revisionId, "RETRY_PARSE", true, null);
        return new ParseRunView(receiptFor(revision), views.artifact(artifact));
    }

    // ---------------- 接收记录 / 异常 ----------------

    public List<SubmissionView> submissions(String status) {
        boolean admin = authorization.isAdmin();
        String actor = authorization.actor();
        List<KnowledgeSubmissionEntity> list = status == null || status.isBlank()
                ? submissions.findAllByOrderByReceivedAtDesc()
                : submissions.findByStatusOrderByReceivedAtDesc(status.trim().toUpperCase(Locale.ROOT));
        int limit = limit(null);
        List<SubmissionView> out = new ArrayList<>();
        for (KnowledgeSubmissionEntity s : list) {
            if (!admin && !actor.equals(s.getSubmittedBy())) {
                continue;
            }
            out.add(submissionView(s));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    public SubmissionView submission(String id) {
        KnowledgeSubmissionEntity s = submissions.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "接收记录不存在"));
        if (!authorization.isAdmin() && !authorization.actor().equals(s.getSubmittedBy())) {
            deny("submission", id, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "接收记录不存在");
        }
        return submissionView(s);
    }

    public List<AnomalyView> anomalies(String status) {
        requireAdmin("anomaly", "LIST");
        List<KnowledgeIngestAnomalyEntity> list = status == null || status.isBlank()
                ? anomalies.findAllByOrderByCreatedAtDesc()
                : anomalies.findByStatusOrderByCreatedAtDesc(status.trim().toUpperCase(Locale.ROOT));
        return list.stream().map(this::anomalyView).toList();
    }

    public AnomalyView resolveAnomaly(Long id) {
        requireAdmin("anomaly", String.valueOf(id));
        KnowledgeIngestAnomalyEntity anomaly = anomalies.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "异常记录不存在"));
        anomaly.setStatus(KnowledgeIngestAnomalyEntity.STATUS_RESOLVED);
        anomaly.setResolvedAt(Instant.now());
        anomaly.setResolvedBy(authorization.actor());
        return anomalyView(anomalies.save(anomaly));
    }

    // ---------------- 资料授权 ----------------

    public List<GrantView> materialGrants(String materialId) {
        requireManagedMaterial(materialId, "LIST_GRANT");
        return grants.findByMaterialIdOrderByCreatedAtAsc(materialId).stream()
                .map(views::grant).toList();
    }

    public GrantView addGrant(String materialId, String subjectType, String subjectId, String permission) {
        KnowledgeMaterialEntity material = requireManagedMaterial(materialId, "ADD_GRANT");
        String type = subjectType == null ? "" : subjectType.trim().toUpperCase(Locale.ROOT);
        if (!SUBJECT_TYPES.contains(type)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "subjectType 仅支持 USER/DEPT/ROLE/PROJECT");
        }
        if (subjectId == null || subjectId.isBlank() || subjectId.length() > 128) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "subjectId 不能为空且不超过 128 字符");
        }
        String perm = permission == null || permission.isBlank()
                ? KnowledgeMaterialGrantEntity.PERMISSION_READ
                : permission.trim().toUpperCase(Locale.ROOT);
        if (!PERMISSIONS.contains(perm)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "permission 仅支持 READ/REVIEW/MANAGE");
        }
        Optional<KnowledgeMaterialGrantEntity> existing = grants
                .findByMaterialIdAndSubjectTypeAndSubjectIdAndPermission(material.getId(), type,
                        subjectId.trim(), perm);
        if (existing.isPresent()) {
            return views.grant(existing.get());
        }
        KnowledgeMaterialGrantEntity grant = new KnowledgeMaterialGrantEntity();
        grant.setMaterialId(material.getId());
        grant.setSubjectType(type);
        grant.setSubjectId(subjectId.trim());
        grant.setPermission(perm);
        grant.setGrantedBy(authorization.actor());
        grant.setCreatedAt(Instant.now());
        audit.record(authorization.actor(), "material", materialId, "ADD_GRANT", true,
                type + ":" + subjectId + ":" + perm);
        return views.grant(grants.save(grant));
    }

    public void removeGrant(String materialId, Long grantId) {
        requireManagedMaterial(materialId, "REMOVE_GRANT");
        KnowledgeMaterialGrantEntity grant = grants.findById(grantId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "授权记录不存在"));
        if (!materialId.equals(grant.getMaterialId())) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "授权记录不存在");
        }
        grants.delete(grant);
        audit.record(authorization.actor(), "material", materialId, "REMOVE_GRANT", true, grant.getSubjectType());
    }

    // ---------------- 内部：ACL 与装配 ----------------

    /** 当前用户可读的最新条目修订；用于列表与条目摘要，避免泄露不可读草稿。 */
    private KnowledgeItemRevisionEntity readableRepresentative(KnowledgeItemEntity item) {
        for (KnowledgeItemRevisionEntity revision :
                itemRevisionRepo.findByItemIdOrderByRevisionNoDesc(item.getId())) {
            if (itemAuthorization.canRead(revision)) {
                return revision;
            }
        }
        return null;
    }

    private KnowledgeMaterialEntity requireReadableMaterial(String materialId) {
        KnowledgeMaterialEntity material = materials.findById(materialId).orElse(null);
        if (material == null || !authorization.canReadMaterial(material)) {
            deny("material", materialId, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "资料不存在或无权访问");
        }
        audit.record(authorization.actor(), "material", materialId, "VIEW", true, null);
        return material;
    }

    private KnowledgeMaterialRevisionEntity requireReadableRevision(String revisionId) {
        KnowledgeMaterialRevisionEntity revision = revisions.findById(revisionId).orElse(null);
        boolean readable = revision != null && materials.findById(revision.getMaterialId())
                .map(authorization::canReadMaterial).orElse(false);
        if (!readable) {
            deny("material-revision", revisionId, "VIEW");
            throw new DevMindException(ErrorCode.NOT_FOUND, "资料修订不存在或无权访问");
        }
        audit.record(authorization.actor(), "material-revision", revisionId, "VIEW", true, null);
        return revision;
    }

    private KnowledgeArtifactEntity readableArtifact(String revisionId) {
        return artifacts.latestReadable(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.CONFLICT,
                        "该修订尚无可用正文（解析失败或尚未解析），可重试解析"));
    }

    private KnowledgeMaterialEntity requireManagedMaterial(String materialId, String action) {
        KnowledgeMaterialEntity material = materials.findById(materialId).orElse(null);
        if (!authorization.canManageMaterial(material)) {
            deny("material", materialId, action);
            throw new DevMindException(ErrorCode.NOT_FOUND, "资料不存在或无权访问");
        }
        return material;
    }

    private void requireAdmin(String resourceType, String resourceId) {
        if (!authorization.isAdmin()) {
            deny(resourceType, resourceId, "ADMIN");
            throw new DevMindException(ErrorCode.FORBIDDEN, "仅管理员可操作知识接收异常");
        }
    }

    private void deny(String resourceType, String resourceId, String action) {
        audit.record(authorization.actor(), resourceType, resourceId, action, false, "ACL_DENY");
    }

    private JsonNode parseOutline(KnowledgeArtifactEntity artifact) {
        try {
            JsonNode node = mapper.readTree(artifact.getOutlineJson());
            return node.isArray() ? node : mapper.createArrayNode();
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "知识正文目录损坏，无法读取");
        }
    }

    private String matchField(KnowledgeMaterialRevisionEntity revision, KnowledgeArtifactEntity artifact,
                              String needle) {
        if (contains(revision.getTitle(), needle)) return revision.getTitle();
        if (contains(revision.getTags(), needle)) return revision.getTags();
        if (contains(revision.getContentSnapshot(), needle)) return revision.getContentSnapshot();
        if (artifact != null && contains(artifact.getBody(), needle)) return artifact.getBody();
        return null;
    }

    private static boolean contains(String text, String needle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static String firstContaining(String needle, String... candidates) {
        for (String candidate : candidates) {
            if (contains(candidate, needle)) {
                return candidate;
            }
        }
        return null;
    }

    private static String snippet(String text, String needle) {
        if (text == null) {
            return null;
        }
        int idx = text.toLowerCase(Locale.ROOT).indexOf(needle);
        if (idx < 0) {
            idx = 0;
        }
        int start = Math.max(0, idx - 60);
        int end = Math.min(text.length(), idx + needle.length() + 120);
        String s = text.substring(start, end).replace('\n', ' ').trim();
        return (start > 0 ? "…" : "") + s + (end < text.length() ? "…" : "");
    }

    private int limit(Integer size) {
        int max = props.getMaxSearchSize();
        if (size == null) {
            return max;
        }
        if (size <= 0) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "size 必须大于 0");
        }
        return Math.min(size, max);
    }

    private ReceiptView receiptFor(KnowledgeMaterialRevisionEntity revision) {
        return new ReceiptView(null, null, null, revision.getMaterialId(), revision.getId(),
                revision.getRevisionNo(), revision.getSourceRevision(), "REGISTERED",
                revision.getParseStatus(), true, revision.getAnalysisMode(),
                revision.getAnalysisTemplateKey(), revision.getAnalysisTemplateVersion(),
                revision.getAnalysisRunId());
    }

    private SubmissionView submissionView(KnowledgeSubmissionEntity s) {
        return new SubmissionView(s.getId(), s.getSourceInstanceId(), s.getSubmissionKey(),
                s.getProtocolVersion(), s.getSourceRecordId(), s.getSourceRevision(), s.getContentDigest(),
                s.getSubmittedBy(), s.getStatus(), s.getMaterialId(), s.getRevisionId(), s.getError(),
                s.getReceivedAt(), s.getDecidedAt(), s.getAnalysisMode(), s.getAnalysisTemplateKey(),
                s.getAnalysisTemplateVersion(), s.getAnalysisRunId());
    }

    private AnomalyView anomalyView(KnowledgeIngestAnomalyEntity a) {
        return new AnomalyView(a.getId(), a.getSourceInstanceId(), a.getSourceRecordId(), a.getSourceRevision(),
                a.getExistingRevisionId(), a.getIncomingDigest(), a.getDetails(), a.getStatus(),
                a.getCreatedAt(), a.getResolvedAt(), a.getResolvedBy());
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static int integer(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? 0 : v.asInt();
    }

    public record OriginalFile(byte[] bytes, String contentType, String originalName) {
    }
}
