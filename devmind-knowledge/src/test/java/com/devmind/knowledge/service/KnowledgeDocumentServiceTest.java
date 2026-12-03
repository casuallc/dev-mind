package com.devmind.knowledge.service;

import com.devmind.attachment.dto.AttachmentView;
import com.devmind.attachment.service.AttachmentService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import com.devmind.knowledge.model.KnowledgeDomain;
import com.devmind.knowledge.repo.KnowledgeDocumentRepository;
import com.devmind.knowledge.repo.KnowledgeDocumentRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeDomainRepository;
import com.devmind.task.service.AsyncTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** KnowledgeDocumentService 单元测试（CAP-117 FR-06/FR-09）：mock 仓储 + 内存 Map 往返，覆盖状态机迁移矩阵。 */
class DocumentServiceTest {

    private KnowledgeDocumentRepository documentRepo;
    private KnowledgeDocumentRevisionRepository revisionRepo;
    private AttachmentService attachmentService;
    private AsyncTaskService asyncTaskService;
    private KnowledgeDocumentService service;

    private final AtomicLong docSeq = new AtomicLong(0);
    private final AtomicLong revSeq = new AtomicLong(0);
    private final Map<Long, KnowledgeDocument> documents = new HashMap<>();
    private final Map<Long, KnowledgeDocumentRevision> revisions = new HashMap<>();

    private KnowledgeDomain domain;

    @BeforeEach
    void setUp() {
        documentRepo = mock(KnowledgeDocumentRepository.class);
        revisionRepo = mock(KnowledgeDocumentRevisionRepository.class);
        attachmentService = mock(AttachmentService.class);
        asyncTaskService = mock(AsyncTaskService.class);
        KnowledgeDomainRepository domainRepo = mock(KnowledgeDomainRepository.class);
        domain = new KnowledgeDomain();
        domain.setId(1L);
        domain.setCode("DELIVERY");
        domain.setName("实施交付");
        when(domainRepo.findById(1L)).thenReturn(Optional.of(domain));
        service = new KnowledgeDocumentService(documentRepo, revisionRepo,
                new KnowledgeDomainService(domainRepo), attachmentService, asyncTaskService,
                new KnowledgeProperties(), new ObjectMapper());

        when(documentRepo.save(any(KnowledgeDocument.class))).thenAnswer(inv -> {
            KnowledgeDocument d = inv.getArgument(0);
            if (d.getId() == null) {
                d.setId(docSeq.incrementAndGet());
            }
            documents.put(d.getId(), d);
            return d;
        });
        when(documentRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(documents.get(inv.getArgument(0))));
        when(revisionRepo.save(any(KnowledgeDocumentRevision.class))).thenAnswer(inv -> {
            KnowledgeDocumentRevision r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(revSeq.incrementAndGet());
            }
            revisions.put(r.getId(), r);
            return r;
        });
        when(revisionRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(revisions.get(inv.getArgument(0))));
        when(revisionRepo.findTopByDocumentIdOrderByRevisionSeqDesc(any(Long.class)))
                .thenAnswer(inv -> revisions.values().stream()
                        .filter(r -> r.getDocumentId().equals(inv.getArgument(0)))
                        .max(java.util.Comparator.comparing(KnowledgeDocumentRevision::getRevisionSeq)));
        when(attachmentService.upload(any(), anyString(), anyString())).thenAnswer(
                inv -> new AttachmentView("att-1", "f.md", "text/markdown", 10L, "PRIVATE",
                        false, "/api/attachments/att-1/raw", inv.getArgument(2), null, null,
                        "tester", Instant.now()));
        when(asyncTaskService.submit(anyString(), anyString(), any())).thenReturn("task-1");
    }

    private MockMultipartFile mdFile() {
        return new MockMultipartFile("file", "guide.md", "text/markdown",
                "# 指南".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private com.devmind.knowledge.dto.DocumentView uploadDoc() {
        return service.upload(mdFile(), 1L, null, null, null, null, "tester");
    }

    /** 把上传文档的当前修订置为解析成功（模拟 ParseTaskHandler 完成） */
    private KnowledgeDocumentRevision markParseSuccess(Long docId) {
        KnowledgeDocument doc = documents.get(docId);
        KnowledgeDocumentRevision r = revisions.get(doc.getCurrentRevisionId());
        r.setParseStatus(KnowledgeDocumentRevision.PARSE_SUCCESS);
        return r;
    }

    @Test
    void uploadCreatesDraftWithPendingRevisionAndParseTask() {
        var view = uploadDoc();
        assertEquals(KnowledgeDocument.STATUS_DRAFT, view.status());
        assertEquals("guide", view.title());
        KnowledgeDocumentRevision r = revisions.get(view.currentRevisionId());
        assertEquals(1, r.getRevisionSeq());
        assertEquals("V1.0", r.getRevisionLabel());
        assertEquals(KnowledgeDocumentRevision.PARSE_PENDING, r.getParseStatus());
        assertEquals("att-1", r.getSourceAttachmentId());
        verify(asyncTaskService).submit(eq("knowledge.parse"), anyString(), any());
    }

    @Test
    void uploadRejectsUnknownDomain() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.upload(mdFile(), 999L, null, null, null, null, "tester"));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void submitForReviewRequiresParseSuccess() {
        var view = uploadDoc();
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.submitForReview(view.id()));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void reviewApproveActivatesAndSharesSourceAttachment() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        service.submitForReview(view.id());
        var reviewed = service.review(view.id(), true);
        assertEquals(KnowledgeDocument.STATUS_ACTIVE, reviewed.status());
        assertEquals(KnowledgeDocument.QUALITY_VERIFIED, reviewed.qualityStatus());
        verify(attachmentService).updateScopeSystem("att-1", "SHARED");
    }

    @Test
    void reviewRejectReturnsToDraftWithoutSharing() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        service.submitForReview(view.id());
        var reviewed = service.review(view.id(), false);
        assertEquals(KnowledgeDocument.STATUS_DRAFT, reviewed.status());
        verify(attachmentService, never()).updateScopeSystem(anyString(), anyString());
    }

    @Test
    void reviewRequiresPendingReview() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        assertThrows(DevMindException.class, () -> service.review(view.id(), true));
    }

    @Test
    void markdownRevisionIncrementsSeqAndDemotesActiveBackToDraft() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        service.submitForReview(view.id());
        service.review(view.id(), true);
        var rev2 = service.createMarkdownRevision(view.id(), "新正文", "V1.1 修订", null, "tester");
        assertEquals(2, rev2.revisionSeq());
        assertEquals("V1.1", rev2.revisionLabel());
        assertEquals(KnowledgeDocumentRevision.PARSE_SUCCESS, rev2.parseStatus());
        assertEquals("新正文", revisions.get(rev2.id()).getContentMarkdown());
        KnowledgeDocument doc = documents.get(view.id());
        assertEquals(KnowledgeDocument.STATUS_DRAFT, doc.getStatus());
        assertEquals(rev2.id(), doc.getCurrentRevisionId());
    }

    @Test
    void revisionBlockedWhilePendingReviewAndArchived() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        service.submitForReview(view.id());
        assertThrows(DevMindException.class,
                () -> service.createMarkdownRevision(view.id(), "x", null, null, "tester"));
        // 退回草稿后归档，归档为终态
        service.review(view.id(), false);
        service.changeStatus(view.id(), KnowledgeDocument.STATUS_ARCHIVED);
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.createMarkdownRevision(view.id(), "x", null, null, "tester"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void statusTransitionMatrix() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        service.submitForReview(view.id());
        service.review(view.id(), true);
        // ACTIVE ↔ DISABLED
        assertEquals(KnowledgeDocument.STATUS_DISABLED,
                service.changeStatus(view.id(), KnowledgeDocument.STATUS_DISABLED).status());
        assertEquals(KnowledgeDocument.STATUS_ACTIVE,
                service.changeStatus(view.id(), KnowledgeDocument.STATUS_ACTIVE).status());
        // ACTIVE → ARCHIVED ok；ARCHIVED 为终态
        assertEquals(KnowledgeDocument.STATUS_ARCHIVED,
                service.changeStatus(view.id(), KnowledgeDocument.STATUS_ARCHIVED).status());
        assertThrows(DevMindException.class,
                () -> service.changeStatus(view.id(), KnowledgeDocument.STATUS_ACTIVE));
        assertThrows(DevMindException.class,
                () -> service.changeStatus(view.id(), KnowledgeDocument.STATUS_ARCHIVED));
    }

    @Test
    void draftCannotBeDisabledDirectly() {
        var view = uploadDoc();
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.changeStatus(view.id(), KnowledgeDocument.STATUS_DISABLED));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void reparseOnlyFailedRevisionsWithSourceFile() {
        var view = uploadDoc();
        KnowledgeDocumentRevision r = revisions.get(view.currentRevisionId());
        // PENDING → 不可重解析
        assertThrows(DevMindException.class, () -> service.reparse(r.getId()));
        // FAILED → 重投
        r.setParseStatus(KnowledgeDocumentRevision.PARSE_FAILED);
        r.setParseError("PARSE_EMPTY");
        var reparsed = service.reparse(r.getId());
        assertEquals(KnowledgeDocumentRevision.PARSE_PENDING, reparsed.parseStatus());
        // Markdown 修订无源文件
        var rev2 = service.createMarkdownRevision(view.id(), "正文", null, null, "tester");
        revisions.get(rev2.id()).setParseStatus(KnowledgeDocumentRevision.PARSE_FAILED);
        DevMindException ex = assertThrows(DevMindException.class, () -> service.reparse(rev2.id()));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void fileRevisionUploadsPrivateAttachmentAndSubmitsParse() {
        var view = uploadDoc();
        markParseSuccess(view.id());
        var rev2 = service.createFileRevision(view.id(), mdFile(), "V2", null, "tester");
        assertEquals(2, rev2.revisionSeq());
        assertEquals(KnowledgeDocumentRevision.PARSE_PENDING, rev2.parseStatus());
        verify(attachmentService, org.mockito.Mockito.times(2))
                .upload(any(), eq("PRIVATE"), anyString());
    }
}
