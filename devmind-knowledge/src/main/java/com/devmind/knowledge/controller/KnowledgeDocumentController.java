package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.DocumentView;
import com.devmind.knowledge.service.DocumentService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/** 知识文档端点（CAP-117 M1）。写接口权限在 ApiPermissionCatalog 登记（create/edit/review）。 */
@RestController
@RequestMapping("/api/knowledge/documents")
public class KnowledgeDocumentController {

    private final DocumentService documentService;
    private final IdentityService identityService;

    public KnowledgeDocumentController(DocumentService documentService, IdentityService identityService) {
        this.documentService = documentService;
        this.identityService = identityService;
    }

    /** 上传建档（multipart）：附件 PRIVATE → 文档 DRAFT + 首修订 PENDING → 异步解析。 */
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
}
