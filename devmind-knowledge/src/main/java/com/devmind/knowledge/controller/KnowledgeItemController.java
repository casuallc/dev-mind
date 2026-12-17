package com.devmind.knowledge.controller;

import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemGrantRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.RelationRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.RelationReviewRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.RevokeGrantRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ReviewRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemGrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemView;
import com.devmind.knowledge.dto.KnowledgeViews.RelationView;
import com.devmind.knowledge.service.KnowledgeAccessGateway;
import com.devmind.knowledge.service.KnowledgeItemService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-119 FR-05 REST API：知识草稿/提交/审核发布/关系/结论授权 + 条目读取。
 * 权限判定全在服务层；未授权读取统一 404。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeItemController {

    private final KnowledgeItemService items;
    private final KnowledgeAccessGateway gateway;

    public KnowledgeItemController(KnowledgeItemService items, KnowledgeAccessGateway gateway) {
        this.items = items;
        this.gateway = gateway;
    }

    // ---------------- 草稿 / 审核 ----------------

    @PostMapping("/items")
    public ItemDetailView create(@RequestBody ItemDraftRequest request) {
        return items.create(request);
    }

    @PutMapping("/item-revisions/{id}/draft")
    public ItemRevisionView saveDraft(@PathVariable String id, @RequestBody ItemDraftRequest request) {
        return items.saveDraft(id, request);
    }

    @PostMapping("/item-revisions/{id}/submit")
    public ItemRevisionView submit(@PathVariable String id) {
        return items.submit(id);
    }

    @PostMapping("/item-revisions/{id}/review")
    public ItemRevisionView review(@PathVariable String id, @RequestBody ReviewRequest request) {
        return items.review(id, request);
    }

    @PostMapping("/item-revisions/{id}/drafts")
    public ItemRevisionView newDraft(@PathVariable String id) {
        return items.createDraftFrom(id);
    }

    // ---------------- 删除（FR-22） ----------------

    /** 删除修订：仅 DRAFT（作者/审核人/ADMIN）或 ARCHIVED（审核人/ADMIN）；最后一条修订删除后条目随删。 */
    @DeleteMapping("/item-revisions/{id}")
    public void deleteRevision(@PathVariable String id) {
        items.deleteRevision(id);
    }

    /** 条目级删除：条目下无 PUBLISHED/PENDING_REVIEW 修订时级联全删。 */
    @DeleteMapping("/items/{id}")
    public void deleteItem(@PathVariable String id) {
        items.deleteItem(id);
    }

    // ---------------- 查询 ----------------

    @GetMapping("/items")
    public List<ItemView> items(@RequestParam(required = false) String status,
                                @RequestParam(required = false) String domain,
                                @RequestParam(required = false) String contentType,
                                @RequestParam(required = false) Integer size) {
        return gateway.items(status, domain, contentType, size);
    }

    @GetMapping("/items/{id}")
    public ItemDetailView item(@PathVariable String id) {
        return gateway.item(id);
    }

    @GetMapping("/items/{id}/revisions")
    public List<ItemRevisionView> itemRevisions(@PathVariable String id) {
        return gateway.itemRevisions(id);
    }

    @GetMapping("/item-revisions/{id}")
    public ItemRevisionView itemRevision(@PathVariable String id) {
        return gateway.itemRevision(id);
    }

    // ---------------- 关系 ----------------

    @PostMapping("/item-revisions/{id}/relations")
    public RelationView proposeRelation(@PathVariable String id, @RequestBody RelationRequest request) {
        return items.proposeRelation(id, request);
    }

    @GetMapping("/items/{id}/relations")
    public List<RelationView> itemRelations(@PathVariable String id) {
        return gateway.itemRelations(id);
    }

    @PostMapping("/relations/{id}/review")
    public RelationView reviewRelation(@PathVariable Long id, @RequestBody RelationReviewRequest request) {
        return items.reviewRelation(id, request.action(), request.comment());
    }

    // ---------------- 条目结论授权 ----------------

    @GetMapping("/item-revisions/{id}/grants")
    public List<ItemGrantView> grants(@PathVariable String id) {
        return gateway.itemGrants(id);
    }

    @PostMapping("/item-revisions/{id}/grants")
    public ItemGrantView addGrant(@PathVariable String id, @RequestBody ItemGrantRequest request) {
        return items.addGrant(id, request);
    }

    @DeleteMapping("/item-revisions/{id}/grants/{grantId}")
    public ItemGrantView revokeGrant(@PathVariable String id, @PathVariable Long grantId,
                                     @RequestBody(required = false) RevokeGrantRequest request) {
        return items.revokeGrant(id, grantId, request == null ? null : request.reason());
    }
}
