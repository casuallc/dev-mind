package com.devmind.knowledge.gateway;

import com.devmind.attachment.service.AttachmentService;
import com.devmind.auth.IdentityService;
import com.devmind.auth.model.UserEntity;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import com.devmind.knowledge.repo.KnowledgeDocumentRepository;
import com.devmind.knowledge.repo.KnowledgeDocumentRevisionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DefaultKnowledgeAccessGateway 单元测试：M1 简化可见性（FR-12）+ 审计钩子回调。 */
class GatewayVisibilityTest {

    private KnowledgeDocumentRepository documentRepo;
    private KnowledgeDocumentRevisionRepository revisionRepo;
    private IdentityService identityService;
    private KnowledgeAccessAuditHook auditHook;
    private DefaultKnowledgeAccessGateway gateway;

    private final Map<Long, KnowledgeDocument> documents = new HashMap<>();
    private final Map<Long, KnowledgeDocumentRevision> revisions = new HashMap<>();
    private String actor = "alice";
    private boolean admin;

    @BeforeEach
    void setUp() {
        documentRepo = mock(KnowledgeDocumentRepository.class);
        revisionRepo = mock(KnowledgeDocumentRevisionRepository.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        identityService = mock(IdentityService.class);
        auditHook = mock(KnowledgeAccessAuditHook.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<KnowledgeAccessAuditHook> hookProvider = mock(ObjectProvider.class);
        when(hookProvider.getIfAvailable()).thenReturn(auditHook);
        gateway = new DefaultKnowledgeAccessGateway(documentRepo, revisionRepo,
                attachmentService, identityService, hookProvider);

        when(documentRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(documents.get(inv.getArgument(0))));
        when(revisionRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(revisions.get(inv.getArgument(0))));
        when(identityService.currentActor()).thenAnswer(inv -> actor);
        when(identityService.currentUser()).thenAnswer(inv -> {
            UserEntity u = new UserEntity();
            u.setUsername(actor);
            u.setRole(admin ? UserEntity.ROLE_ADMIN : UserEntity.ROLE_DEVELOPER);
            return Optional.of(u);
        });
    }

    private KnowledgeDocument doc(Long id, String status, String author) {
        KnowledgeDocument d = new KnowledgeDocument();
        d.setId(id);
        d.setTitle("doc-" + id);
        d.setStatus(status);
        d.setAuthor(author);
        d.setCreatedAt(Instant.now());
        documents.put(id, d);
        return d;
    }

    private KnowledgeDocumentRevision revision(Long id, Long docId, String attachmentId) {
        KnowledgeDocumentRevision r = new KnowledgeDocumentRevision();
        r.setId(id);
        r.setDocumentId(docId);
        r.setRevisionSeq(1);
        r.setContentMarkdown("# 正文");
        r.setSourceAttachmentId(attachmentId);
        revisions.put(id, r);
        return r;
    }

    @Test
    void activeDocVisibleToAnyone() {
        doc(1L, KnowledgeDocument.STATUS_ACTIVE, "bob");
        KnowledgeDocument found = gateway.requireVisibleDocument(1L);
        assertEquals(1L, found.getId());
        assertTrue(gateway.isVisible(1L));
    }

    @Test
    void draftInvisibleToNonAuthor() {
        doc(1L, KnowledgeDocument.STATUS_DRAFT, "bob");
        actor = "alice";
        DevMindException ex = assertThrows(DevMindException.class,
                () -> gateway.requireVisibleDocument(1L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        assertFalse(gateway.isVisible(1L));
    }

    @Test
    void draftVisibleToAuthor() {
        doc(1L, KnowledgeDocument.STATUS_DRAFT, "alice");
        actor = "alice";
        assertEquals(1L, gateway.requireVisibleDocument(1L).getId());
    }

    @Test
    void draftAndPendingVisibleToAdmin() {
        doc(1L, KnowledgeDocument.STATUS_DRAFT, "bob");
        doc(2L, KnowledgeDocument.STATUS_PENDING_REVIEW, "bob");
        actor = "carol";
        admin = true;
        assertEquals(1L, gateway.requireVisibleDocument(1L).getId());
        assertEquals(2L, gateway.requireVisibleDocument(2L).getId());
    }

    @Test
    void missingDocumentIs404() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> gateway.requireVisibleDocument(999L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void revisionVisibilityFollowsParentDocument() {
        doc(1L, KnowledgeDocument.STATUS_DRAFT, "bob");
        revision(10L, 1L, null);
        actor = "alice";
        DevMindException ex = assertThrows(DevMindException.class,
                () -> gateway.requireVisibleRevision(10L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
        actor = "bob";
        assertEquals("# 正文", gateway.getContent(10L));
    }

    @Test
    void contentAccessTriggersAuditHook() {
        doc(1L, KnowledgeDocument.STATUS_ACTIVE, "bob");
        revision(10L, 1L, null);
        actor = "alice";
        gateway.getContent(10L);
        verify(auditHook).onDocumentAccess(eq("alice"), eq(1L), eq("content"));
    }

    @Test
    void sourceOnMarkdownRevisionIs404() {
        doc(1L, KnowledgeDocument.STATUS_ACTIVE, "bob");
        revision(10L, 1L, null);
        DevMindException ex = assertThrows(DevMindException.class,
                () -> gateway.getSource(10L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void searchPassesNullActorForAdminAndRealActorForUser() {
        actor = "carol";
        admin = true;
        gateway.searchVisible(null, null, null, null, 0, 20);
        verify(documentRepo).searchVisible(any(), any(), any(), any(), eq(null), any());
        admin = false;
        gateway.searchVisible(null, null, null, null, 0, 20);
        verify(documentRepo).searchVisible(any(), any(), any(), any(), eq("carol"), any());
    }
}
