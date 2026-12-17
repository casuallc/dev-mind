package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ApplicabilityInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.EvidenceInput;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemGrantRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.RelationRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ReviewRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ApplicabilityView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemEvidenceView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemGrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemView;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-05：知识草稿生命周期、发布闸门、证据/适用性、关系与结论授权。
 * 仓储用内存 Map + Mockito 桩；视图装配器打桩，聚焦写入语义。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeItemServiceTest {

    @Mock KnowledgeItemRepository items;
    @Mock KnowledgeItemRevisionRepository revisions;
    @Mock KnowledgeItemRevisionDomainRepository revisionDomains;
    @Mock KnowledgeItemRevisionContentTypeRepository revisionContentTypes;
    @Mock KnowledgeEvidenceRepository evidences;
    @Mock KnowledgeItemApplicabilityRepository applicability;
    @Mock KnowledgeItemGrantRepository itemGrants;
    @Mock KnowledgeRelationRepository relations;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeMaterialRevisionRepository materialRevisions;
    @Mock KnowledgeBusinessDomainRepository domains;
    @Mock KnowledgeContentTypeRepository contentTypes;
    @Mock KnowledgeAuthorizationService authorization;
    @Mock KnowledgeItemAuthorizationService itemAuthorization;
    @Mock KnowledgeAuditService audit;
    @Mock KnowledgeItemViewAssembler views;

    private final ObjectMapper mapper = JsonMapper.builder().build();
    private final Map<String, KnowledgeItemEntity> itemMap = new HashMap<>();
    private final Map<String, KnowledgeItemRevisionEntity> revisionMap = new HashMap<>();
    private final List<KnowledgeItemRevisionDomainEntity> domainRows = new ArrayList<>();
    private final List<KnowledgeItemRevisionContentTypeEntity> typeRows = new ArrayList<>();
    private final List<KnowledgeEvidenceEntity> evidenceRows = new ArrayList<>();
    private final List<KnowledgeItemApplicabilityEntity> applicabilityRows = new ArrayList<>();
    private final List<KnowledgeItemGrantEntity> grantRows = new ArrayList<>();
    private final List<KnowledgeRelationEntity> relationRows = new ArrayList<>();
    private final Map<String, KnowledgeMaterialEntity> materialMap = new HashMap<>();
    private final Map<String, KnowledgeMaterialRevisionEntity> materialRevisionMap = new HashMap<>();
    private final AtomicLong rowSeq = new AtomicLong(1000);

    private KnowledgeItemService service;

    @BeforeEach
    void setUp() {
        service = new KnowledgeItemService(items, revisions, revisionDomains, revisionContentTypes,
                evidences, applicability, itemGrants, relations, materials, materialRevisions,
                domains, contentTypes, authorization, itemAuthorization, audit, views, mapper);

        when(authorization.actor()).thenReturn("alice");
        when(authorization.roleCode()).thenReturn("DEVELOPER");
        when(authorization.canReadRevision(anyString())).thenAnswer(inv ->
                materialRevisionMap.containsKey(inv.getArgument(0, String.class)));

        when(itemAuthorization.canRead(any())).thenReturn(true);
        when(itemAuthorization.canEdit(any())).thenAnswer(inv -> {
            KnowledgeItemRevisionEntity r = inv.getArgument(0);
            return r != null && KnowledgeItemStatus.DRAFT.equals(r.getStatus());
        });
        when(itemAuthorization.canReview(any())).thenReturn(true);
        when(itemAuthorization.isAuthor(any())).thenReturn(true);
        when(itemAuthorization.canReadEvidence(any())).thenReturn(true);
        when(itemAuthorization.evidenceStale(any())).thenReturn(false);

        when(items.save(any())).thenAnswer(inv -> {
            KnowledgeItemEntity e = inv.getArgument(0);
            itemMap.put(e.getId(), e);
            return e;
        });
        when(items.findById(anyString())).thenAnswer(inv -> Optional.ofNullable(itemMap.get(inv.getArgument(0))));

        when(revisions.save(any())).thenAnswer(inv -> {
            KnowledgeItemRevisionEntity e = inv.getArgument(0);
            revisionMap.put(e.getId(), e);
            return e;
        });
        when(revisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(revisionMap.get(inv.getArgument(0))));
        when(revisions.findByItemIdOrderByRevisionNoDesc(anyString())).thenAnswer(inv ->
                revisionMap.values().stream()
                        .filter(r -> r.getItemId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparingInt(KnowledgeItemRevisionEntity::getRevisionNo).reversed())
                        .toList());
        when(revisions.findFirstByItemIdOrderByRevisionNoDesc(anyString())).thenAnswer(inv ->
                revisionMap.values().stream()
                        .filter(r -> r.getItemId().equals(inv.getArgument(0)))
                        .max(Comparator.comparingInt(KnowledgeItemRevisionEntity::getRevisionNo)));

        when(revisionDomains.save(any())).thenAnswer(inv -> {
            KnowledgeItemRevisionDomainEntity e = inv.getArgument(0);
            e.setId(rowSeq.incrementAndGet());
            domainRows.add(e);
            return e;
        });
        when(revisionDomains.findByItemRevisionId(anyString())).thenAnswer(inv ->
                domainRows.stream().filter(r -> r.getItemRevisionId().equals(inv.getArgument(0))).toList());
        doAnswer(inv -> {
            domainRows.removeIf(r -> r.getItemRevisionId().equals(inv.getArgument(0)));
            return null;
        }).when(revisionDomains).deleteByItemRevisionId(anyString());

        when(revisionContentTypes.save(any())).thenAnswer(inv -> {
            KnowledgeItemRevisionContentTypeEntity e = inv.getArgument(0);
            e.setId(rowSeq.incrementAndGet());
            typeRows.add(e);
            return e;
        });
        when(revisionContentTypes.findByItemRevisionId(anyString())).thenAnswer(inv ->
                typeRows.stream().filter(r -> r.getItemRevisionId().equals(inv.getArgument(0))).toList());
        doAnswer(inv -> {
            typeRows.removeIf(r -> r.getItemRevisionId().equals(inv.getArgument(0)));
            return null;
        }).when(revisionContentTypes).deleteByItemRevisionId(anyString());

        when(evidences.save(any())).thenAnswer(inv -> {
            KnowledgeEvidenceEntity e = inv.getArgument(0);
            e.setId(rowSeq.incrementAndGet());
            evidenceRows.add(e);
            return e;
        });
        when(evidences.findById(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return evidenceRows.stream().filter(e -> id.equals(e.getId())).findFirst();
        });
        when(evidences.findByItemRevisionIdOrderByIdAsc(anyString())).thenAnswer(inv ->
                evidenceRows.stream().filter(e -> e.getItemRevisionId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparing(KnowledgeEvidenceEntity::getId)).toList());
        doAnswer(inv -> {
            evidenceRows.removeIf(e -> e.getItemRevisionId().equals(inv.getArgument(0)));
            return null;
        }).when(evidences).deleteByItemRevisionId(anyString());

        when(applicability.save(any())).thenAnswer(inv -> {
            KnowledgeItemApplicabilityEntity e = inv.getArgument(0);
            e.setId(rowSeq.incrementAndGet());
            applicabilityRows.add(e);
            return e;
        });
        when(applicability.findByItemRevisionIdOrderByIdAsc(anyString())).thenAnswer(inv ->
                applicabilityRows.stream().filter(r -> r.getItemRevisionId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparing(KnowledgeItemApplicabilityEntity::getId)).toList());
        doAnswer(inv -> {
            applicabilityRows.removeIf(r -> r.getItemRevisionId().equals(inv.getArgument(0)));
            return null;
        }).when(applicability).deleteByItemRevisionId(anyString());

        when(itemGrants.save(any())).thenAnswer(inv -> {
            KnowledgeItemGrantEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(rowSeq.incrementAndGet());
            }
            grantRows.add(e);
            return e;
        });
        when(itemGrants.findById(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return grantRows.stream().filter(g -> id.equals(g.getId())).findFirst();
        });
        when(itemGrants.findByItemRevisionIdOrderByCreatedAtAsc(anyString())).thenAnswer(inv ->
                grantRows.stream().filter(g -> g.getItemRevisionId().equals(inv.getArgument(0))).toList());
        when(itemGrants.findByItemRevisionIdAndSubjectTypeAndSubjectIdAndStatus(
                anyString(), anyString(), anyString(), anyString())).thenAnswer(inv ->
                grantRows.stream().filter(g -> g.getItemRevisionId().equals(inv.getArgument(0))
                        && g.getSubjectType().equals(inv.getArgument(1))
                        && g.getSubjectId().equals(inv.getArgument(2))
                        && g.getStatus().equals(inv.getArgument(3))).findFirst());

        when(relations.save(any())).thenAnswer(inv -> {
            KnowledgeRelationEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(rowSeq.incrementAndGet());
            }
            relationRows.add(e);
            return e;
        });
        when(relations.findById(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return relationRows.stream().filter(r -> id.equals(r.getId())).findFirst();
        });
        when(relations.findBySourceItemRevisionIdInOrTargetItemRevisionIdInOrderByIdAsc(
                any(), any())).thenAnswer(inv -> relationRows.stream()
                .filter(r -> ((java.util.Collection<String>) inv.getArgument(0))
                        .contains(r.getSourceItemRevisionId())
                        || ((java.util.Collection<String>) inv.getArgument(1))
                        .contains(r.getTargetItemRevisionId()))
                .toList());
        doAnswer(inv -> {
            relationRows.removeAll(inv.getArgument(0));
            return null;
        }).when(relations).deleteAll(any());
        doAnswer(inv -> {
            grantRows.removeIf(g -> g.getItemRevisionId().equals(inv.getArgument(0)));
            return null;
        }).when(itemGrants).deleteByItemRevisionId(anyString());
        doAnswer(inv -> {
            revisionMap.remove(((KnowledgeItemRevisionEntity) inv.getArgument(0)).getId());
            return null;
        }).when(revisions).delete(any());
        doAnswer(inv -> {
            ((Iterable<KnowledgeItemRevisionEntity>) inv.getArgument(0))
                    .forEach(r -> revisionMap.remove(r.getId()));
            return null;
        }).when(revisions).deleteAll(any());
        doAnswer(inv -> {
            itemMap.remove(((KnowledgeItemEntity) inv.getArgument(0)).getId());
            return null;
        }).when(items).delete(any());

        when(domains.findById(anyString())).thenAnswer(inv -> {
            String code = inv.getArgument(0);
            if (!Set.of("RND", "TECH").contains(code)) {
                return Optional.empty();
            }
            KnowledgeBusinessDomainEntity d = new KnowledgeBusinessDomainEntity();
            d.setCode(code);
            d.setName(code);
            return Optional.of(d);
        });
        when(contentTypes.findById(anyString())).thenAnswer(inv -> {
            String code = inv.getArgument(0);
            if (!Set.of("GUIDE", "CONCEPT").contains(code)) {
                return Optional.empty();
            }
            KnowledgeContentTypeEntity c = new KnowledgeContentTypeEntity();
            c.setCode(code);
            c.setName(code);
            return Optional.of(c);
        });

        KnowledgeMaterialEntity material = new KnowledgeMaterialEntity();
        material.setId("mat_1");
        material.setSourceInstanceId("manual");
        material.setSourceRecordId("rec-1");
        material.setSensitivity("INTERNAL");
        material.setAccessMode(KnowledgeMaterialEntity.ACCESS_PRIVATE);
        materialMap.put(material.getId(), material);
        KnowledgeMaterialRevisionEntity mrev = new KnowledgeMaterialRevisionEntity();
        mrev.setId("mrev_1");
        mrev.setMaterialId("mat_1");
        mrev.setRevisionNo(1);
        materialRevisionMap.put(mrev.getId(), mrev);
        KnowledgeMaterialRevisionEntity mrev2 = new KnowledgeMaterialRevisionEntity();
        mrev2.setId("mrev_2");
        mrev2.setMaterialId("mat_1");
        mrev2.setRevisionNo(2);
        materialRevisionMap.put(mrev2.getId(), mrev2);

        when(materials.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(materialMap.get(inv.getArgument(0))));
        when(materialRevisions.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(materialRevisionMap.get(inv.getArgument(0))));
        when(materialRevisions.findFirstByMaterialIdOrderByRevisionNoDesc(anyString()))
                .thenAnswer(inv -> materialRevisionMap.values().stream()
                        .filter(r -> r.getMaterialId().equals(inv.getArgument(0)))
                        .max(Comparator.comparingInt(KnowledgeMaterialRevisionEntity::getRevisionNo)));

        when(views.item(any())).thenAnswer(inv -> itemView(inv.getArgument(0)));
        when(views.revision(any(), anyBoolean())).thenAnswer(inv -> revisionView(inv.getArgument(0)));
        when(views.grant(any())).thenAnswer(inv -> {
            KnowledgeItemGrantEntity g = inv.getArgument(0);
            return new ItemGrantView(g.getId(), g.getItemRevisionId(), g.getSubjectType(),
                    g.getSubjectId(), g.getStatus(), g.getGrantedBy(), g.getCreatedAt(),
                    g.getRevokedBy(), g.getRevokedAt(), g.getRevokeReason());
        });
        when(views.relation(any())).thenAnswer(inv -> {
            KnowledgeRelationEntity r = inv.getArgument(0);
            return new RelationView(r.getId(), r.getSourceItemRevisionId(), r.getTargetItemRevisionId(),
                    r.getRelationType(), r.getStatus(), null, null, "alice", Instant.now(),
                    r.getConfirmedBy(), null, r.getComment());
        });
    }

    // ---------------- 草稿与发布 ----------------

    @Test
    void createDraftWithEvidenceComputesSensitivityAndPublishes() {
        ItemDetailView detail = service.create(guideRequest("VERSION"));
        assertThat(detail.revisions()).hasSize(1);
        KnowledgeItemRevisionEntity revision = onlyRevision();
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.DRAFT);
        assertThat(revision.isNeedsVerification()).isFalse();
        assertThat(revision.getSensitivity()).isEqualTo("INTERNAL");
        assertThat(evidenceRows).hasSize(1);
        assertThat(domainRows).hasSize(1);
        assertThat(typeRows).hasSize(1);

        service.submit(revision.getId());
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.PENDING_REVIEW);
        assertThat(revision.getSubmittedAt()).isNotNull();

        service.review(revision.getId(), new ReviewRequest("PUBLISH", "通过"));
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.PUBLISHED);
        assertThat(revision.getPublishedAt()).isNotNull();
        assertThat(revision.getEffectiveScopeSnapshot()).contains("\"sensitivity\":\"INTERNAL\"")
                .contains("\"materialId\":\"mat_1\"");
        KnowledgeItemEntity item = itemMap.get(revision.getItemId());
        assertThat(item.getStatus()).isEqualTo(KnowledgeItemStatus.PUBLISHED);
        assertThat(item.getCurrentPublishedRevisionId()).isEqualTo(revision.getId());
        assertThat(item.getPrimaryDomainCode()).isEqualTo("RND");
        assertThat(item.getPrimaryContentTypeCode()).isEqualTo("GUIDE");
    }

    @Test
    void createWithoutEvidenceMarksNeedsVerificationAndBlocksPublish() {
        ItemDraftRequest request = new ItemDraftRequest("缺证草稿", "结论", null,
                List.of("RND"), "RND", List.of("CONCEPT"), "CONCEPT", List.of(), List.of(), null);
        service.create(request);
        KnowledgeItemRevisionEntity revision = onlyRevision();
        assertThat(revision.isNeedsVerification()).isTrue();
        assertThat(revision.getSensitivity()).isEqualTo(KnowledgeMaterialEntity.SENSITIVITY_RESTRICTED);

        service.submit(revision.getId());
        assertThatThrownBy(() -> service.review(revision.getId(), new ReviewRequest("PUBLISH", null)))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.PENDING_REVIEW);
    }

    @Test
    void publishRequiresConfirmedVersionForVersionSensitiveType() {
        service.create(guideRequest(null));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        assertThatThrownBy(() -> service.review(revision.getId(), new ReviewRequest("PUBLISH", null)))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("适用版本");
    }

    @Test
    void publishRequiresPrimaryClassification() {
        ItemDraftRequest request = new ItemDraftRequest("无主分类", "结论", null,
                List.of("RND"), null, List.of("CONCEPT"), null,
                List.of(new EvidenceInput("mrev_1", "SECTION", "s1", "引文")), List.of(), null);
        service.create(request);
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        assertThatThrownBy(() -> service.review(revision.getId(), new ReviewRequest("PUBLISH", null)))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("主业务领域");
    }

    @Test
    void reviewReturnPutsDraftBackToAuthor() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("RETURN", "补充证据"));
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.DRAFT);
        assertThat(revision.getSubmittedAt()).isNull();
        assertThat(revision.getReviewComment()).isEqualTo("补充证据");
        assertThat(itemMap.get(revision.getItemId()).getStatus()).isEqualTo(KnowledgeItemStatus.DRAFT);
    }

    @Test
    void publishedRevisionCannotBeEditedOrResubmitted() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));

        assertThatThrownBy(() -> service.saveDraft(revision.getId(), guideRequest("VERSION")))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
        assertThatThrownBy(() -> service.submit(revision.getId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
    }

    @Test
    void newDraftFromPublishedRevisionCopiesEvidenceAndApplicability() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));

        service.createDraftFrom(revision.getId());
        assertThat(revisionMap).hasSize(2);
        KnowledgeItemRevisionEntity draft = revisionMap.values().stream()
                .filter(r -> r.getRevisionNo() == 2).findFirst().orElseThrow();
        assertThat(draft.getStatus()).isEqualTo(KnowledgeItemStatus.DRAFT);
        assertThat(draft.getTitle()).isEqualTo(revision.getTitle());
        assertThat(evidenceRows.stream().filter(e -> e.getItemRevisionId().equals(draft.getId()))).hasSize(1);
        assertThat(applicabilityRows.stream().filter(a -> a.getItemRevisionId().equals(draft.getId())))
                .hasSize(1);
        KnowledgeItemEntity item = itemMap.get(draft.getItemId());
        assertThat(item.getLatestRevisionNo()).isEqualTo(2);
        assertThat(item.getStatus()).isEqualTo(KnowledgeItemStatus.DRAFT);
    }

    @Test
    void saveDraftReplacesEvidenceAndClassification() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.saveDraft(revision.getId(), new ItemDraftRequest("修改后", "新结论", "摘要",
                List.of("TECH"), "TECH", List.of("CONCEPT"), "CONCEPT",
                List.of(new EvidenceInput("mrev_2", "PAGE", "3", "另一处引文")), List.of(), null));

        assertThat(evidenceRows).hasSize(1);
        assertThat(evidenceRows.get(0).getMaterialRevisionId()).isEqualTo("mrev_2");
        assertThat(domainRows).hasSize(1);
        assertThat(domainRows.get(0).getCode()).isEqualTo("TECH");
        assertThat(typeRows).hasSize(1);
        assertThat(typeRows.get(0).getCode()).isEqualTo("CONCEPT");
        assertThat(revision.getTitle()).isEqualTo("修改后");
    }

    @Test
    void createStoresSuggestedClassificationSeparatelyAndHonorsNeedsVerification() {
        ItemDraftRequest request = new ItemDraftRequest("AI 回流", "结论", null,
                List.of("RND"), "RND", List.of("GUIDE"), "GUIDE",
                List.of(new EvidenceInput("mrev_1", "SECTION", "s1", "引文")), List.of(),
                "aran_1", List.of("RND", "TECH"), List.of("UNKNOWN", "CONCEPT"),
                List.of("mrev_1", "mrev_2"), true);

        service.create(request);

        KnowledgeItemRevisionEntity revision = onlyRevision();
        assertThat(revision.isNeedsVerification()).isTrue();
        assertThat(revision.getUpstreamAnalysisRunId()).isEqualTo("aran_1");
        assertThat(revision.getUpstreamInputRevisionIdsJson())
                .contains("mrev_1").contains("mrev_2");
        assertThat(domainRows)
                .filteredOn(r -> KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(r.getValueSource()))
                .extracting(KnowledgeItemRevisionDomainEntity::getCode)
                .containsExactly("RND");
        // AI 建议与人工确认分列保存：重复/未知项忽略，只补差集
        assertThat(domainRows)
                .filteredOn(r -> KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED.equals(r.getValueSource()))
                .extracting(KnowledgeItemRevisionDomainEntity::getCode)
                .containsExactly("TECH");
        assertThat(typeRows)
                .filteredOn(r -> KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED.equals(r.getValueSource()))
                .extracting(KnowledgeItemRevisionContentTypeEntity::getCode)
                .containsExactly("CONCEPT");
    }

    @Test
    void saveDraftReplacesSuggestionsWithoutPromotingThemToConfirmed() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();

        service.saveDraft(revision.getId(), new ItemDraftRequest("仅建议", "结论", null,
                List.of(), null, List.of(), null,
                List.of(new EvidenceInput("mrev_1", "SECTION", "s1", "引文")), List.of(),
                "aran_2", List.of("TECH"), List.of("CONCEPT"), List.of("mrev_1"), null));

        assertThat(domainRows).hasSize(1);
        assertThat(domainRows.get(0).getCode()).isEqualTo("TECH");
        assertThat(domainRows.get(0).getValueSource())
                .isEqualTo(KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED);
        assertThat(typeRows).hasSize(1);
        assertThat(typeRows.get(0).getCode()).isEqualTo("CONCEPT");
        assertThat(typeRows.get(0).getValueSource())
                .isEqualTo(KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED);
        assertThat(revision.isNeedsVerification()).isFalse();
    }

    @Test
    void newDraftCopiesUpstreamInputRevisionIds() {
        ItemDraftRequest request = new ItemDraftRequest("安装指南", "V8 安装结论", "适用 V8",
                List.of("RND"), "RND", List.of("GUIDE"), "GUIDE",
                List.of(new EvidenceInput("mrev_1", "SECTION", "sec-1", "原文引文")),
                List.of(new ApplicabilityInput("VERSION", "EQ", "V8", null, null, null, true)),
                "aran_1", null, null, List.of("mrev_1", "mrev_2"), null);
        service.create(request);
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));

        service.createDraftFrom(revision.getId());

        KnowledgeItemRevisionEntity draft = revisionMap.values().stream()
                .filter(r -> r.getRevisionNo() == 2).findFirst().orElseThrow();
        assertThat(draft.getUpstreamAnalysisRunId()).isEqualTo("aran_1");
        assertThat(draft.getUpstreamInputRevisionIdsJson())
                .contains("mrev_1").contains("mrev_2");
    }

    @Test
    void createRejectsUnknownClassificationAndUnreadableEvidence() {
        ItemDraftRequest unknown = new ItemDraftRequest("t", "c", null,
                List.of("NOPE"), null, List.of("CONCEPT"), null, List.of(), List.of(), null);
        assertThatThrownBy(() -> service.create(unknown))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.BAD_REQUEST);

        ItemDraftRequest unreadable = new ItemDraftRequest("t", "c", null,
                List.of("RND"), null, List.of("CONCEPT"), null,
                List.of(new EvidenceInput("mrev_404", "SECTION", "s1", "q")), List.of(), null);
        assertThatThrownBy(() -> service.create(unreadable))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
    }

    @Test
    void nonAuthorCannotEditOrSubmitReadableDraft() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        when(itemAuthorization.canEdit(any())).thenReturn(false);
        when(itemAuthorization.isAuthor(any())).thenReturn(false);

        assertThatThrownBy(() -> service.saveDraft(revision.getId(), guideRequest("VERSION")))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> service.submit(revision.getId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.FORBIDDEN);
    }

    // ---------------- 关系与授权 ----------------

    @Test
    void relationsStartProposedAndAreConfirmedByReviewer() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity first = onlyRevision();
        service.submit(first.getId());
        service.review(first.getId(), new ReviewRequest("PUBLISH", null));
        service.createDraftFrom(first.getId());

        KnowledgeItemRevisionEntity draft = revisionMap.values().stream()
                .filter(r -> r.getRevisionNo() == 2).findFirst().orElseThrow();
        RelationView view = service.proposeRelation(draft.getId(),
                new RelationRequest(first.getId(), "SUPPLEMENT", null, null, "补充说明"));
        assertThat(view.status()).isEqualTo(KnowledgeRelationEntity.STATUS_PROPOSED);

        RelationView reviewed = service.reviewRelation(view.id(), "CONFIRM", "同意");
        assertThat(reviewed.status()).isEqualTo(KnowledgeRelationEntity.STATUS_CONFIRMED);
    }

    @Test
    void conclusionGrantsAreIdempotentAndRevocable() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));

        ItemGrantView first = service.addGrant(revision.getId(), new ItemGrantRequest("USER", "bob"));
        ItemGrantView again = service.addGrant(revision.getId(), new ItemGrantRequest("user", "bob"));
        assertThat(grantRows).hasSize(1);
        assertThat(again.id()).isEqualTo(first.id());

        ItemGrantView revoked = service.revokeGrant(revision.getId(), first.id(), "离岗");
        assertThat(revoked.status()).isEqualTo(KnowledgeItemGrantEntity.STATUS_REVOKED);
        assertThat(grantRows.get(0).getRevokeReason()).isEqualTo("离岗");
    }

    // ---------------- 删除（FR-22） ----------------

    @Test
    void deleteDraftRevisionCascadesAndRemovesEmptyItem() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        String itemId = revision.getItemId();

        service.deleteRevision(revision.getId());

        assertThat(revisionMap).isEmpty();
        assertThat(itemMap).isEmpty();
        assertThat(domainRows).isEmpty();
        assertThat(typeRows).isEmpty();
        assertThat(evidenceRows).isEmpty();
        assertThat(applicabilityRows).isEmpty();
        verify(audit).record(eq("alice"), eq("knowledge-item-revision"), eq(revision.getId()),
                eq("DELETE"), eq(true), eq(itemId));
    }

    @Test
    void deleteDraftRevisionKeepsPublishedSiblingAndRestoresItemStatus() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity first = onlyRevision();
        service.submit(first.getId());
        service.review(first.getId(), new ReviewRequest("PUBLISH", null));
        service.createDraftFrom(first.getId());
        KnowledgeItemRevisionEntity draft = revisionMap.values().stream()
                .filter(r -> r.getRevisionNo() == 2).findFirst().orElseThrow();

        service.deleteRevision(draft.getId());

        assertThat(revisionMap).hasSize(1);
        KnowledgeItemEntity item = itemMap.get(first.getItemId());
        assertThat(item.getStatus()).isEqualTo(KnowledgeItemStatus.PUBLISHED);
        // 修订号不复用：latestRevisionNo 保持已分配过的最大值
        assertThat(item.getLatestRevisionNo()).isEqualTo(2);
        assertThat(item.getCurrentPublishedRevisionId()).isEqualTo(first.getId());
        // 仅草稿挂接被清理，已发布修订的证据保留
        assertThat(evidenceRows).allMatch(e -> e.getItemRevisionId().equals(first.getId()));
    }

    @Test
    void deletePublishedOrPendingRevisionIsRejected() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        assertThatThrownBy(() -> service.deleteRevision(revision.getId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);

        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));
        assertThatThrownBy(() -> service.deleteRevision(revision.getId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void archivedRevisionDeletableByReviewer() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));
        service.review(revision.getId(), new ReviewRequest("ARCHIVE", "下线"));
        assertThat(revision.getStatus()).isEqualTo(KnowledgeItemStatus.ARCHIVED);

        service.deleteRevision(revision.getId());

        assertThat(revisionMap).isEmpty();
        assertThat(itemMap).isEmpty();
    }

    @Test
    void deleteDraftByNonAuthorNonReviewerIsNotFound() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        when(itemAuthorization.canEdit(any())).thenReturn(false);
        when(itemAuthorization.canReview(any())).thenReturn(false);

        assertThatThrownBy(() -> service.deleteRevision(revision.getId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.NOT_FOUND);
        assertThat(revisionMap).hasSize(1);
    }

    @Test
    void deleteRevisionCascadesRelationsOnBothSides() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity first = onlyRevision();
        service.submit(first.getId());
        service.review(first.getId(), new ReviewRequest("PUBLISH", null));

        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity second = revisionMap.values().stream()
                .filter(r -> !r.getId().equals(first.getId())).findFirst().orElseThrow();
        service.proposeRelation(second.getId(),
                new RelationRequest(first.getId(), "SUPPLEMENT", null, null, "补充"));
        assertThat(relationRows).hasSize(1);

        // 删除关系源（草稿）：关系行随删，目标（已发布）不受影响
        service.deleteRevision(second.getId());
        assertThat(relationRows).isEmpty();
        assertThat(revisionMap).containsKey(first.getId());
    }

    @Test
    void deleteItemCascadesAllDeletableRevisions() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        String itemId = revision.getItemId();

        service.deleteItem(itemId);

        assertThat(itemMap).isEmpty();
        assertThat(revisionMap).isEmpty();
        assertThat(evidenceRows).isEmpty();
        verify(audit).record(eq("alice"), eq("knowledge-item"), eq(itemId),
                eq("DELETE"), eq(true), eq("revisions=1"));
    }

    @Test
    void deleteItemWithPublishedOrPendingRevisionIsRejected() {
        service.create(guideRequest("VERSION"));
        KnowledgeItemRevisionEntity revision = onlyRevision();
        service.submit(revision.getId());
        assertThatThrownBy(() -> service.deleteItem(revision.getItemId()))
                .isInstanceOf(DevMindException.class)
                .extracting(e -> ((DevMindException) e).getErrorCode())
                .isEqualTo(ErrorCode.CONFLICT);

        service.review(revision.getId(), new ReviewRequest("PUBLISH", null));
        assertThatThrownBy(() -> service.deleteItem(revision.getItemId()))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("PUBLISHED");
        assertThat(revisionMap).hasSize(1);
    }

    // ---------------- 帮助 ----------------

    private ItemDraftRequest guideRequest(String versionValue) {
        List<ApplicabilityInput> applicabilityInputs = versionValue == null ? List.of()
                : List.of(new ApplicabilityInput("VERSION", "EQ", versionValue, null, null, null, true));
        return new ItemDraftRequest("安装指南", "V8 安装结论", "适用 V8",
                List.of("RND"), "RND", List.of("GUIDE"), "GUIDE",
                List.of(new EvidenceInput("mrev_1", "SECTION", "sec-1", "原文引文")),
                applicabilityInputs, null);
    }

    private KnowledgeItemRevisionEntity onlyRevision() {
        assertThat(revisionMap).hasSize(1);
        return revisionMap.values().iterator().next();
    }

    private static ItemView itemView(KnowledgeItemEntity item) {
        return new ItemView(item.getId(), "t", item.getStatus(), "INTERNAL", item.getLatestRevisionNo(),
                item.getCurrentPublishedRevisionId(), item.getPrimaryDomainCode(),
                item.getPrimaryContentTypeCode(), false, false, item.getCreatedBy(),
                item.getCreatedAt(), item.getUpdatedAt());
    }

    private static ItemRevisionView revisionView(KnowledgeItemRevisionEntity r) {
        return new ItemRevisionView(r.getId(), r.getItemId(), r.getRevisionNo(), r.getTitle(),
                r.getConclusion(), r.getApplicabilitySummary(), r.getStatus(), r.getSensitivity(),
                r.isNeedsVerification(), r.getEffectiveScopeSnapshot(), false, true,
                List.<ItemEvidenceView>of(), List.<ApplicabilityView>of(),
                List.of(), List.of(), null, null, r.getCreatedBy(), r.getCreatedAt(),
                r.getSubmittedAt(), r.getReviewedBy(), r.getReviewedAt(), r.getReviewComment(),
                r.getPublishedAt(), r.getUpstreamAnalysisRunId(), List.of(), null, null);
    }
}
