package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.ApplicabilityRequest;
import com.devmind.knowledge.dto.ApplicabilityView;
import com.devmind.knowledge.dto.DocumentUpdateRequest;
import com.devmind.knowledge.dto.DocumentView;
import com.devmind.knowledge.dto.MarkdownRevisionRequest;
import com.devmind.knowledge.dto.ReviewRequest;
import com.devmind.knowledge.dto.RevisionView;
import com.devmind.knowledge.dto.StatusRequest;
import com.devmind.knowledge.service.ApplicabilityService;
import com.devmind.knowledge.service.DocumentService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 知识文档端点（CAP-117 M1）。写接口权限在 ApiPermissionCatalog 登记（create/edit/review）。 */
@RestController
@RequestMapping("/api/knowledge/documents")
public class KnowledgeDocumentController {

    private final DocumentService documentService;
    private final ApplicabilityService applicabilityService;
    private final IdentityService identityService;

    public KnowledgeDocumentController(DocumentService documentService,
                                       ApplicabilityService applicabilityService,
                                       IdentityService identityService) {
        this.documentService = documentService;
        this.applicabilityService = applicabilityService;
        this.identityService = identityService;
    }

    /** 上传建档（multipart）：附件 PRIVATE → 文档 DRAFT + 首修订 V1.0 PENDING → 异步解析。 */
    @PostMapping
    public DocumentView upload(@RequestParam("file") MultipartFile file,
                               @RequestParam("domainId") Long domainId,
                               @RequestParam(name = "title", required = false) String title,
                               @RequestParam(name = "summary", required = false) String summary,
                               @RequestParam(name = "docType", required = false) String docType,
                               @RequestParam(name = "applicabilityMode", required = false) String applicabilityMode) {
        return documentService.upload(file, domainId, title, summary, docType,
                applicabilityMode, identityService.currentActor());
    }

    /** 基本信息编辑（标题/摘要/类型）。 */
    @PutMapping("/{id}")
    public DocumentView update(@PathVariable("id") Long id,
                               @Valid @RequestBody DocumentUpdateRequest request) {
        return documentService.update(id, request.title(), request.summary(), request.docType());
    }

    /** 文件修订（multipart）：新附件 + 异步解析。 */
    @PostMapping("/{id}/revisions")
    public RevisionView createFileRevision(@PathVariable("id") Long id,
                                           @RequestParam("file") MultipartFile file,
                                           @RequestParam(name = "changeNote", required = false) String changeNote,
                                           @RequestParam(name = "applicabilityMode", required = false) String applicabilityMode) {
        return documentService.createFileRevision(id, file, changeNote, applicabilityMode,
                identityService.currentActor());
    }

    /** Markdown 直接修订（正文即时入库）。 */
    @PostMapping("/{id}/revisions/markdown")
    public RevisionView createMarkdownRevision(@PathVariable("id") Long id,
                                               @Valid @RequestBody MarkdownRevisionRequest request) {
        return documentService.createMarkdownRevision(id, request.contentMarkdown(),
                request.changeNote(), request.applicabilityMode(), identityService.currentActor());
    }

    /** 提交审核：DRAFT → PENDING_REVIEW。 */
    @PostMapping("/{id}/submit")
    public DocumentView submit(@PathVariable("id") Long id) {
        return documentService.submitForReview(id);
    }

    /** 审核：通过 → ACTIVE（源文件转 SHARED）/ 退回 → DRAFT。 */
    @PostMapping("/{id}/review")
    public DocumentView review(@PathVariable("id") Long id,
                               @Valid @RequestBody ReviewRequest request) {
        return documentService.review(id, Boolean.TRUE.equals(request.approve()));
    }

    /** 状态变更：ACTIVE↔DISABLED / →ARCHIVED（终态）。 */
    @PostMapping("/{id}/status")
    public DocumentView changeStatus(@PathVariable("id") Long id,
                                     @Valid @RequestBody StatusRequest request) {
        return documentService.changeStatus(id, request.target());
    }

    /** 重解析：FAILED 修订重投解析任务。 */
    @PostMapping("/revisions/{revisionId}/reparse")
    public RevisionView reparse(@PathVariable("revisionId") Long revisionId) {
        return documentService.reparse(revisionId);
    }

    /** 查询修订适用性（FR-08）：模式 + 明细行（SPECIFIED 才有行）。 */
    @GetMapping("/revisions/{revisionId}/applicability")
    public ApplicabilityView getApplicability(@PathVariable("revisionId") Long revisionId) {
        return applicabilityService.getApplicability(revisionId);
    }

    /** 设置修订适用性：SPECIFIED 全量替换明细；GENERAL/UNKNOWN 清空明细。 */
    @PutMapping("/revisions/{revisionId}/applicability")
    public ApplicabilityView setApplicability(@PathVariable("revisionId") Long revisionId,
                                              @Valid @RequestBody ApplicabilityRequest request) {
        return applicabilityService.setApplicability(revisionId, request);
    }
}
