package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeEvidenceEntity;
import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeItemStatus;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeEvidenceRepository;
import com.devmind.knowledge.repo.KnowledgeItemGrantRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * CAP-119 §7：条目级 ACL 全部失败关闭；发布后结论授权与证据权限分离；
 * 未发布内容仅作者/审核人/ADMIN 可见。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeItemAuthorizationServiceTest {

    @Mock KnowledgeEvidenceRepository evidences;
    @Mock KnowledgeItemGrantRepository itemGrants;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeMaterialRevisionRepository materialRevisions;
    @Mock KnowledgeAuthorizationService authorization;

    private KnowledgeItemAuthorizationService service;
    private KnowledgeMaterialEntity material;
    private KnowledgeMaterialRevisionEntity cited;

    @BeforeEach
    void setUp() {
        service = new KnowledgeItemAuthorizationService(evidences, itemGrants, materials,
                materialRevisions, authorization);

        when(authorization.actor()).thenReturn("alice");
        when(authorization.roleCode()).thenReturn("DEVELOPER");
        when(authorization.isAdmin()).thenReturn(false);
        when(authorization.canReviewMaterial(any())).thenReturn(false);

        material = new KnowledgeMaterialEntity();
        material.setId("mat_1");
        material.setMaintainer("bob");
        material.setSensitivity("INTERNAL");
        when(materials.findById(anyString())).thenAnswer(inv ->
                "mat_1".equals(inv.getArgument(0)) ? Optional.of(material) : Optional.empty());

        cited = new KnowledgeMaterialRevisionEntity();
        cited.setId("mrev_1");
        cited.setMaterialId("mat_1");
        cited.setRevisionNo(1);
        when(materialRevisions.findById(anyString())).thenAnswer(inv ->
                "mrev_1".equals(inv.getArgument(0)) ? Optional.of(cited) : Optional.empty());
        when(materialRevisions.findFirstByMaterialIdOrderByRevisionNoDesc(anyString()))
                .thenAnswer(inv -> Optional.of(cited));

        when(evidences.findByItemRevisionIdOrderByIdAsc(anyString())).thenReturn(List.of());
        when(itemGrants.findByItemRevisionIdOrderByCreatedAtAsc(anyString())).thenReturn(List.of());
    }

    @Test
    void draftAuthorCanReadAndEdit() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.DRAFT, "alice");

        assertThat(service.canRead(revision)).isTrue();
        assertThat(service.canEdit(revision)).isTrue();
        assertThat(service.canReadEvidence(revision)).isTrue();
    }

    @Test
    void draftStrangerIsDenied() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.DRAFT, "bob");

        assertThat(service.canRead(revision)).isFalse();
        assertThat(service.canEdit(revision)).isFalse();
        assertThat(service.canReview(revision)).isFalse();
    }

    @Test
    void reviewerByEvidenceCanReadAndReviewButNotEdit() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.DRAFT, "bob");
        withEvidence("irev_1");
        when(authorization.canReviewMaterial(material)).thenReturn(true);

        assertThat(service.canRead(revision)).isTrue();
        assertThat(service.canReview(revision)).isTrue();
        assertThat(service.canReadEvidence(revision)).isTrue();
        assertThat(service.canEdit(revision)).isFalse();
    }

    @Test
    void publishedRevisionIsReadableOnlyWhenEvidenceReadable() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.PUBLISHED, "bob");
        withEvidence("irev_1");
        when(authorization.canReadRevision("mrev_1")).thenReturn(true);

        assertThat(service.canRead(revision)).isTrue();
        assertThat(service.canReadEvidence(revision)).isTrue();
        assertThat(service.conclusionGranted(revision)).isFalse();
    }

    @Test
    void conclusionGrantAllowsReadingWithoutEvidence() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.PUBLISHED, "bob");
        withEvidence("irev_1");
        when(authorization.canReadRevision("mrev_1")).thenReturn(false);
        when(itemGrants.findByItemRevisionIdOrderByCreatedAtAsc("irev_1"))
                .thenReturn(List.of(grant("USER", "alice", KnowledgeItemGrantEntity.STATUS_ACTIVE)));

        assertThat(service.conclusionGranted(revision)).isTrue();
        assertThat(service.canRead(revision)).isTrue();
        assertThat(service.canReadEvidence(revision)).isFalse();
    }

    @Test
    void roleGrantAndRevokedGrantAreHonored() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.PUBLISHED, "bob");
        withEvidence("irev_1");
        when(authorization.canReadRevision("mrev_1")).thenReturn(false);
        when(itemGrants.findByItemRevisionIdOrderByCreatedAtAsc("irev_1")).thenReturn(List.of(
                grant("ROLE", "DEVELOPER", KnowledgeItemGrantEntity.STATUS_ACTIVE),
                grant("USER", "alice", KnowledgeItemGrantEntity.STATUS_REVOKED)));

        assertThat(service.conclusionGranted(revision)).isTrue();
        assertThat(service.canRead(revision)).isTrue();
    }

    @Test
    void publishedRevisionWithoutGrantOrEvidenceIsDenied() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.PUBLISHED, "bob");
        withEvidence("irev_1");
        when(authorization.canReadRevision("mrev_1")).thenReturn(false);

        assertThat(service.canRead(revision)).isFalse();
    }

    @Test
    void authorizationErrorsFailClosed() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.DRAFT, "bob");
        when(evidences.findByItemRevisionIdOrderByIdAsc("irev_1"))
                .thenThrow(new IllegalStateException("db down"));

        assertThat(service.canRead(revision)).isFalse();
        assertThat(service.canReview(revision)).isFalse();
        assertThat(service.canReadEvidence(revision)).isFalse();
    }

    @Test
    void evidenceIsStaleWhenCitedRevisionIsNotLatest() {
        KnowledgeItemRevisionEntity revision = revision("irev_1", KnowledgeItemStatus.PUBLISHED, "bob");
        withEvidence("irev_1");
        KnowledgeMaterialRevisionEntity latest = new KnowledgeMaterialRevisionEntity();
        latest.setId("mrev_2");
        latest.setMaterialId("mat_1");
        latest.setRevisionNo(2);
        when(materialRevisions.findFirstByMaterialIdOrderByRevisionNoDesc("mat_1"))
                .thenReturn(Optional.of(latest));

        assertThat(service.evidenceStale(revision)).isTrue();

        when(materialRevisions.findFirstByMaterialIdOrderByRevisionNoDesc("mat_1"))
                .thenReturn(Optional.of(cited));
        assertThat(service.evidenceStale(revision)).isFalse();
    }

    private void withEvidence(String revisionId) {
        KnowledgeEvidenceEntity evidence = new KnowledgeEvidenceEntity();
        evidence.setId(1L);
        evidence.setItemRevisionId(revisionId);
        evidence.setMaterialRevisionId("mrev_1");
        evidence.setLocatorType(KnowledgeEvidenceEntity.LOCATOR_SECTION);
        evidence.setLocator("sec-1");
        List<KnowledgeEvidenceEntity> list = new ArrayList<>();
        list.add(evidence);
        when(evidences.findByItemRevisionIdOrderByIdAsc(revisionId)).thenReturn(list);
    }

    private static KnowledgeItemRevisionEntity revision(String id, String status, String createdBy) {
        KnowledgeItemRevisionEntity revision = new KnowledgeItemRevisionEntity();
        revision.setId(id);
        revision.setStatus(status);
        revision.setCreatedBy(createdBy);
        return revision;
    }

    private static KnowledgeItemGrantEntity grant(String type, String subject, String status) {
        KnowledgeItemGrantEntity grant = new KnowledgeItemGrantEntity();
        grant.setSubjectType(type);
        grant.setSubjectId(subject);
        grant.setStatus(status);
        return grant;
    }
}
