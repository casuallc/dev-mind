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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;

/**
 * 默认可见性实现（CAP-117 FR-12，M1 简化规则）：已发布三态全员可见，
 * DRAFT/PENDING_REVIEW 仅作者 + ADMIN。未授权统一 404 不暴露存在性。
 */
@Component
public class DefaultKnowledgeAccessGateway implements KnowledgeAccessGateway {

    /** 私密状态：仅作者+ADMIN 可见。 */
    private static final Set<String> PRIVATE_STATUSES = Set.of(
            KnowledgeDocument.STATUS_DRAFT, KnowledgeDocument.STATUS_PENDING_REVIEW);

    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentRevisionRepository revisionRepository;
    private final AttachmentService attachmentService;
    private final IdentityService identityService;
    private final ObjectProvider<KnowledgeAccessAuditHook> auditHook;

    public DefaultKnowledgeAccessGateway(KnowledgeDocumentRepository documentRepository,
                                         KnowledgeDocumentRevisionRepository revisionRepository,
                                         AttachmentService attachmentService,
                                         IdentityService identityService,
                                         ObjectProvider<KnowledgeAccessAuditHook> auditHook) {
        this.documentRepository = documentRepository;
        this.revisionRepository = revisionRepository;
        this.attachmentService = attachmentService;
        this.identityService = identityService;
        this.auditHook = auditHook;
    }

    @Override
    public KnowledgeDocument requireVisibleDocument(Long documentId) {
        KnowledgeDocument doc = documentRepository.findById(documentId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + documentId));
        if (!isVisible(doc)) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + documentId);
        }
        audit(currentActor(), doc.getId(), "view");
        return doc;
    }

    @Override
    public KnowledgeDocumentRevision requireVisibleRevision(Long revisionId) {
        KnowledgeDocumentRevision revision = revisionRepository.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "修订不存在: " + revisionId));
        requireVisibleDocument(revision.getDocumentId());
        return revision;
    }

    @Override
    public boolean isVisible(Long documentId) {
        return documentRepository.findById(documentId).map(this::isVisible).orElse(false);
    }

    @Override
    public Page<KnowledgeDocument> searchVisible(Long domainId, String status, String author,
                                                 String keyword, int page, int size) {
        // actor=null 表示 ADMIN 全量可见；否则 SQL 级过滤掉他人草稿/审核中
        String actor = isAdmin() ? null : currentActor();
        return documentRepository.searchVisible(domainId, status, author, keyword, actor,
                PageRequest.of(Math.max(0, page), Math.max(1, Math.min(size, 200)),
                        Sort.by(Sort.Direction.DESC, "updatedAt")));
    }

    @Override
    public List<KnowledgeDocumentRevision> listVisibleRevisions(Long documentId) {
        requireVisibleDocument(documentId);
        return revisionRepository.findByDocumentIdOrderByRevisionSeqDesc(documentId);
    }

    @Override
    public String getContent(Long revisionId) {
        KnowledgeDocumentRevision revision = requireVisibleRevision(revisionId);
        audit(currentActor(), revision.getDocumentId(), "content");
        return revision.getContentMarkdown();
    }

    @Override
    public AttachmentService.RawAttachment getSource(Long revisionId) {
        KnowledgeDocumentRevision revision = requireVisibleRevision(revisionId);
        if (revision.getSourceAttachmentId() == null) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "该修订为 Markdown 直接修订，无源文件");
        }
        audit(currentActor(), revision.getDocumentId(), "source");
        return attachmentService.raw(revision.getSourceAttachmentId());
    }

    private boolean isVisible(KnowledgeDocument doc) {
        if (!PRIVATE_STATUSES.contains(doc.getStatus())) {
            return true;
        }
        return (doc.getAuthor() != null && doc.getAuthor().equals(currentActor())) || isAdmin();
    }

    private boolean isAdmin() {
        return identityService.currentUser()
                .map(u -> UserEntity.ROLE_ADMIN.equals(u.getRole()))
                .orElse(false);
    }

    private String currentActor() {
        return identityService.currentActor();
    }

    private void audit(String actor, Long documentId, String action) {
        KnowledgeAccessAuditHook hook = auditHook.getIfAvailable();
        if (hook != null) {
            hook.onDocumentAccess(actor, documentId, action);
        }
    }
}
