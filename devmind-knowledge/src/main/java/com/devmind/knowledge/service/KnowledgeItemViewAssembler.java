package com.devmind.knowledge.service;

import com.devmind.knowledge.dto.KnowledgeViews.ApplicabilityView;
import com.devmind.knowledge.dto.KnowledgeViews.ClassificationSelection;
import com.devmind.knowledge.dto.KnowledgeViews.ItemEvidenceView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemGrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemView;
import com.devmind.knowledge.dto.KnowledgeViews.RelationView;
import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import com.devmind.knowledge.model.KnowledgeItemEntity;
import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeRelationEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.repo.KnowledgeEvidenceRepository;
import com.devmind.knowledge.repo.KnowledgeItemApplicabilityRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionDomainRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

/** CAP-119 FR-05：条目、修订、证据、适用性、授权与关系视图装配。 */
@Service
public class KnowledgeItemViewAssembler {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeItemViewAssembler.class);

    private final KnowledgeItemRevisionRepository revisions;
    private final KnowledgeItemRevisionDomainRepository revisionDomains;
    private final KnowledgeItemRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeEvidenceRepository evidences;
    private final KnowledgeItemApplicabilityRepository applicability;
    private final KnowledgeItemAuthorizationService authorization;
    private final ObjectMapper mapper;

    public KnowledgeItemViewAssembler(KnowledgeItemRevisionRepository revisions,
                                      KnowledgeItemRevisionDomainRepository revisionDomains,
                                      KnowledgeItemRevisionContentTypeRepository revisionContentTypes,
                                      KnowledgeEvidenceRepository evidences,
                                      KnowledgeItemApplicabilityRepository applicability,
                                      KnowledgeItemAuthorizationService authorization,
                                      ObjectMapper mapper) {
        this.revisions = revisions;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.evidences = evidences;
        this.applicability = applicability;
        this.authorization = authorization;
        this.mapper = mapper;
    }

    public ItemView item(KnowledgeItemEntity item) {
        return item(item, revisions.findFirstByItemIdOrderByRevisionNoDesc(item.getId()).orElse(null));
    }

    /** representative 为当前用户可读的最新修订，避免以不可读草稿的标题/敏感级回显条目。 */
    public ItemView item(KnowledgeItemEntity item, KnowledgeItemRevisionEntity representative) {
        return new ItemView(item.getId(),
                representative == null ? null : representative.getTitle(),
                item.getStatus(),
                representative == null ? null : representative.getSensitivity(),
                item.getLatestRevisionNo(),
                item.getCurrentPublishedRevisionId(),
                item.getPrimaryDomainCode(),
                item.getPrimaryContentTypeCode(),
                representative != null && representative.isNeedsVerification(),
                representative != null && stale(representative),
                item.getCreatedBy(), item.getCreatedAt(), item.getUpdatedAt());
    }

    public ItemRevisionView revision(KnowledgeItemRevisionEntity revision, boolean evidenceVisible) {
        List<KnowledgeItemRevisionDomainEntity> domainRows =
                revisionDomains.findByItemRevisionId(revision.getId());
        List<KnowledgeItemRevisionContentTypeEntity> typeRows =
                revisionContentTypes.findByItemRevisionId(revision.getId());
        List<ItemEvidenceView> evidence = evidenceVisible
                ? evidences.findByItemRevisionIdOrderByIdAsc(revision.getId()).stream()
                        .map(e -> new ItemEvidenceView(e.getId(), e.getMaterialRevisionId(), e.getArtifactId(),
                                e.getLocatorType(), e.getLocator(), e.getQuote(),
                                e.getCreatedBy(), e.getCreatedAt()))
                        .toList()
                : List.of();
        List<ApplicabilityView> applicabilityViews =
                applicability.findByItemRevisionIdOrderByIdAsc(revision.getId()).stream()
                        .map(this::applicability)
                        .toList();
        return new ItemRevisionView(revision.getId(), revision.getItemId(), revision.getRevisionNo(),
                revision.getTitle(), revision.getConclusion(), revision.getApplicabilitySummary(),
                revision.getStatus(), revision.getSensitivity(), revision.isNeedsVerification(),
                revision.getEffectiveScopeSnapshot(), stale(revision), evidenceVisible, evidence,
                applicabilityViews,
                domainRows.stream()
                        .map(r -> new ClassificationSelection(r.getCode(), r.getValueSource(), r.isPrimaryFlag()))
                        .toList(),
                typeRows.stream()
                        .map(r -> new ClassificationSelection(r.getCode(), r.getValueSource(), r.isPrimaryFlag()))
                        .toList(),
                primaryOf(domainRows), primaryOfTypes(typeRows),
                revision.getCreatedBy(), revision.getCreatedAt(), revision.getSubmittedAt(),
                revision.getReviewedBy(), revision.getReviewedAt(), revision.getReviewComment(),
                revision.getPublishedAt(), revision.getUpstreamAnalysisRunId(),
                readRevisionIds(revision.getUpstreamInputRevisionIdsJson()),
                revision.getUpstreamChatId(), readChatSeqs(revision.getUpstreamChatSeqsJson()));
    }

    private List<String> readRevisionIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<List<String>>() {
            });
        } catch (RuntimeException e) {
            log.warn("上游输入修订清单解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<Long> readChatSeqs(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<List<Long>>() {
            });
        } catch (RuntimeException e) {
            log.warn("对话溯源消息序号清单解析失败: {}", e.getMessage());
            return List.of();
        }
    }

    public ItemGrantView grant(KnowledgeItemGrantEntity grant) {
        return new ItemGrantView(grant.getId(), grant.getItemRevisionId(), grant.getSubjectType(),
                grant.getSubjectId(), grant.getStatus(), grant.getGrantedBy(), grant.getCreatedAt(),
                grant.getRevokedBy(), grant.getRevokedAt(), grant.getRevokeReason());
    }

    public RelationView relation(KnowledgeRelationEntity relation) {
        return new RelationView(relation.getId(), relation.getSourceItemRevisionId(),
                relation.getTargetItemRevisionId(), relation.getRelationType(), relation.getStatus(),
                relation.getSourceEvidenceId(), relation.getTargetEvidenceId(),
                relation.getProposedBy(), relation.getCreatedAt(), relation.getConfirmedBy(),
                relation.getConfirmedAt(), relation.getComment());
    }

    private ApplicabilityView applicability(KnowledgeItemApplicabilityEntity row) {
        return new ApplicabilityView(row.getId(), row.getDimension(), row.getOperator(), row.getValue(),
                row.getStartValue(), row.getEndValue(), row.getUnit(), row.getEvidenceId(),
                row.isConfirmed(), row.getConfirmedBy(), row.getConfirmedAt());
    }

    private static String primaryOf(List<KnowledgeItemRevisionDomainEntity> rows) {
        return rows.stream()
                .filter(r -> r.isPrimaryFlag()
                        && KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(r.getValueSource()))
                .map(KnowledgeItemRevisionDomainEntity::getCode)
                .findFirst().orElse(null);
    }

    private static String primaryOfTypes(List<KnowledgeItemRevisionContentTypeEntity> rows) {
        return rows.stream()
                .filter(r -> r.isPrimaryFlag()
                        && KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(r.getValueSource()))
                .map(KnowledgeItemRevisionContentTypeEntity::getCode)
                .findFirst().orElse(null);
    }

    /** 证据过期仅作复核提示；查询异常按过期处理，避免掩盖需复核状态。 */
    private boolean stale(KnowledgeItemRevisionEntity revision) {
        try {
            return authorization.evidenceStale(revision);
        } catch (RuntimeException e) {
            log.warn("证据过期判定失败，按过期处理: itemRevisionId={} errorType={}",
                    revision.getId(), e.getClass().getSimpleName());
            return true;
        }
    }
}
