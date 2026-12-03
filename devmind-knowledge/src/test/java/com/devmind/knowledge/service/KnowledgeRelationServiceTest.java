package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.RelationView;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRelation;
import com.devmind.knowledge.repo.KnowledgeDocumentRelationRepository;
import com.devmind.knowledge.repo.KnowledgeDocumentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** KnowledgeRelationService 单元测试：提案/确认/驳回 + SUPERSEDE 联动（CAP-117 FR-10）。 */
class RelationServiceTest {

    private KnowledgeDocumentRelationRepository relationRepo;
    private KnowledgeDocumentRepository documentRepo;
    private KnowledgeRelationService service;

    private final AtomicLong relationSeq = new AtomicLong(0);
    private final Map<Long, KnowledgeDocument> documents = new HashMap<>();
    private final Map<Long, KnowledgeDocumentRelation> relations = new HashMap<>();

    @BeforeEach
    void setUp() {
        relationRepo = mock(KnowledgeDocumentRelationRepository.class);
        documentRepo = mock(KnowledgeDocumentRepository.class);
        service = new KnowledgeRelationService(relationRepo, documentRepo);

        when(documentRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(documents.get(inv.getArgument(0))));
        when(documentRepo.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            documents.put(d.getId(), d);
            return d;
        });
        when(documentRepo.findAllById(any())).thenAnswer(inv -> {
            Iterable<Long> ids = inv.getArgument(0);
            return ids == null ? List.of()
                    : java.util.stream.StreamSupport.stream(ids.spliterator(), false)
                            .map(documents::get).filter(java.util.Objects::nonNull).toList();
        });

        when(relationRepo.save(any(KnowledgeDocumentRelation.class))).thenAnswer(inv -> {
            KnowledgeDocumentRelation r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(relationSeq.incrementAndGet());
            }
            relations.put(r.getId(), r);
            return r;
        });
        when(relationRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(relations.get(inv.getArgument(0))));
        when(relationRepo.findBySourceDocumentIdAndTargetDocumentIdAndRelationTypeAndStatusIn(
                any(Long.class), any(Long.class), any(String.class), any()))
                .thenAnswer(inv -> relations.values().stream()
                        .filter(r -> r.getSourceDocumentId().equals(inv.getArgument(0))
                                && r.getTargetDocumentId().equals(inv.getArgument(1))
                                && r.getRelationType().equals(inv.getArgument(2))
                                && ((List<String>) inv.getArgument(3)).contains(r.getStatus()))
                        .findFirst());
        when(relationRepo.findByDocumentId(any(Long.class)))
                .thenAnswer(inv -> relations.values().stream()
                        .filter(r -> r.getSourceDocumentId().equals(inv.getArgument(0))
                                || r.getTargetDocumentId().equals(inv.getArgument(0)))
                        .toList());
        when(relationRepo.findAll()).thenAnswer(inv -> List.copyOf(relations.values()));
    }

    private Long doc(String title) {
        KnowledgeDocument d = new KnowledgeDocument();
        d.setId((long) (documents.size() + 1));
        d.setTitle(title);
        d.setStatus(KnowledgeDocument.STATUS_ACTIVE);
        d.setQualityStatus(KnowledgeDocument.QUALITY_VERIFIED);
        d.setCreatedAt(Instant.now());
        documents.put(d.getId(), d);
        return d.getId();
    }

    @Test
    void proposeCreatesProposedRelation() {
        Long a = doc("文档A");
        Long b = doc("文档B");
        RelationView view = service.propose(a, b, KnowledgeDocumentRelation.TYPE_PARALLEL,
                "两篇互补", "alice");
        assertEquals(KnowledgeDocumentRelation.STATUS_PROPOSED, view.status());
        assertEquals("alice", view.proposedBy());
        assertEquals("文档A", view.sourceDocumentTitle());
        assertEquals("文档B", view.targetDocumentTitle());
    }

    @Test
    void proposeRejectsSelfRelation() {
        Long a = doc("文档A");
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.propose(a, a, KnowledgeDocumentRelation.TYPE_PARALLEL, null, "alice"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void duplicateActiveTripleRejectedButReproposeAfterRejectAllowed() {
        Long a = doc("文档A");
        Long b = doc("文档B");
        RelationView first = service.propose(a, b, KnowledgeDocumentRelation.TYPE_SUPPLEMENT,
                null, "alice");
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.propose(a, b, KnowledgeDocumentRelation.TYPE_SUPPLEMENT, null, "bob"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        service.reject(first.id(), "carol");
        RelationView second = service.propose(a, b, KnowledgeDocumentRelation.TYPE_SUPPLEMENT,
                "重提", "bob");
        assertEquals(KnowledgeDocumentRelation.STATUS_PROPOSED, second.status());
    }

    @Test
    void confirmSupersedeMarksTargetOutdated() {
        Long newDoc = doc("新指南");
        Long oldDoc = doc("旧指南");
        RelationView proposed = service.propose(newDoc, oldDoc,
                KnowledgeDocumentRelation.TYPE_SUPERSEDE, null, "alice");
        RelationView confirmed = service.confirm(proposed.id(), "admin");
        assertEquals(KnowledgeDocumentRelation.STATUS_CONFIRMED, confirmed.status());
        assertEquals("admin", confirmed.confirmedBy());
        assertEquals(KnowledgeDocument.QUALITY_OUTDATED, documents.get(oldDoc).getQualityStatus());
        // 生命周期不动：仍为 ACTIVE
        assertEquals(KnowledgeDocument.STATUS_ACTIVE, documents.get(oldDoc).getStatus());
    }

    @Test
    void confirmNonSupersedeLeavesQualityAlone() {
        Long a = doc("文档A");
        Long b = doc("文档B");
        RelationView proposed = service.propose(a, b, KnowledgeDocumentRelation.TYPE_DEPENDS,
                null, "alice");
        service.confirm(proposed.id(), "admin");
        assertEquals(KnowledgeDocument.QUALITY_VERIFIED, documents.get(b).getQualityStatus());
    }

    @Test
    void confirmTerminalRelationRejected() {
        Long a = doc("文档A");
        Long b = doc("文档B");
        RelationView proposed = service.propose(a, b, KnowledgeDocumentRelation.TYPE_PARALLEL,
                null, "alice");
        service.confirm(proposed.id(), "admin");
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.confirm(proposed.id(), "admin"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        DevMindException ex2 = assertThrows(DevMindException.class,
                () -> service.reject(proposed.id(), "admin"));
        assertEquals(ErrorCode.CONFLICT, ex2.getErrorCode());
    }

    @Test
    void rejectMarksRejectedWithoutLinkage() {
        Long newDoc = doc("新指南");
        Long oldDoc = doc("旧指南");
        RelationView proposed = service.propose(newDoc, oldDoc,
                KnowledgeDocumentRelation.TYPE_SUPERSEDE, null, "alice");
        RelationView rejected = service.reject(proposed.id(), "admin");
        assertEquals(KnowledgeDocumentRelation.STATUS_REJECTED, rejected.status());
        assertEquals(KnowledgeDocument.QUALITY_VERIFIED, documents.get(oldDoc).getQualityStatus());
    }

    @Test
    void listResolvesTitlesBothDirections() {
        Long a = doc("文档A");
        Long b = doc("文档B");
        Long c = doc("文档C");
        service.propose(a, b, KnowledgeDocumentRelation.TYPE_SUPPLEMENT, null, "alice");
        service.propose(c, a, KnowledgeDocumentRelation.TYPE_DEPENDS, null, "bob");
        List<RelationView> aroundA = service.list(a);
        assertEquals(2, aroundA.size());
        assertEquals(2, service.list(null).size());
        assertEquals(1, service.list(c).size());
    }

    @Test
    void unknownRelationNotFound() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.confirm(999L, "admin"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }
}
