package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.RelationProposeRequest;
import com.devmind.knowledge.dto.RelationView;
import com.devmind.knowledge.gateway.KnowledgeAccessGateway;
import com.devmind.knowledge.service.KnowledgeRelationService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 文档关联关系端点（CAP-117 FR-10）：提案全员可提，确认/驳回在 ApiPermissionCatalog 登记 manage-relation。 */
@RestController
@RequestMapping("/api/knowledge/relations")
public class KnowledgeRelationController {

    private final KnowledgeRelationService relationService;
    private final KnowledgeAccessGateway gateway;
    private final IdentityService identityService;

    public KnowledgeRelationController(KnowledgeRelationService relationService,
                                       KnowledgeAccessGateway gateway,
                                       IdentityService identityService) {
        this.relationService = relationService;
        this.gateway = gateway;
        this.identityService = identityService;
    }

    /** 双向列出关系（documentId 为空 = 全量）；两端文档任一不可见的关系被过滤（不泄露草稿存在性）。 */
    @GetMapping
    public List<RelationView> list(@RequestParam(name = "documentId", required = false) Long documentId) {
        return relationService.list(documentId).stream()
                .filter(v -> gateway.isVisible(v.sourceDocumentId())
                        && gateway.isVisible(v.targetDocumentId()))
                .toList();
    }

    /** 提案：PROPOSED 待确认，全员可提。 */
    @PostMapping
    public RelationView propose(@Valid @RequestBody RelationProposeRequest request) {
        return relationService.propose(request.sourceDocumentId(), request.targetDocumentId(),
                request.relationType(), request.note(), identityService.currentActor());
    }

    /** 确认：PROPOSED → CONFIRMED；SUPERSEDE 联动目标 OUTDATED。 */
    @PostMapping("/{id}/confirm")
    public RelationView confirm(@PathVariable("id") Long id) {
        return relationService.confirm(id, identityService.currentActor());
    }

    /** 驳回：PROPOSED → REJECTED（终态）。 */
    @PostMapping("/{id}/reject")
    public RelationView reject(@PathVariable("id") Long id) {
        return relationService.reject(id, identityService.currentActor());
    }
}
