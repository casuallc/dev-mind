package com.devmind.knowledge.gateway;

import com.devmind.attachment.service.AttachmentService;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import org.springframework.data.domain.Page;

import java.util.List;

/**
 * 知识库读路径唯一入口（CAP-117 FR-12）：Controller 不直查 repo，一律经 Gateway。
 * M1 简化规则：ACTIVE/DISABLED/ARCHIVED 全员可见，DRAFT/PENDING_REVIEW 仅作者+ADMIN；
 * 未授权一律 404（不暴露存在性）。M4 完整 L1/L2/L3 ACL 只换默认实现，调用方无感。
 */
public interface KnowledgeAccessGateway {

    /** 校验可见性并返回文档；不可见 → 404。 */
    KnowledgeDocument requireVisibleDocument(Long documentId);

    /** 校验所属文档可见性并返回修订；不可见 → 404。 */
    KnowledgeDocumentRevision requireVisibleRevision(Long revisionId);

    /** 文档是否对当前用户可见（关系列表等批量场景过滤用，不抛异常）。 */
    boolean isVisible(Long documentId);

    /** 分页检索：SQL 级可见性过滤（他人草稿/审核中不出现在结果里）。 */
    Page<KnowledgeDocument> searchVisible(Long domainId, String status, String author,
                                          String keyword, int page, int size);

    /** 列出文档修订（先校验文档可见性）。 */
    List<KnowledgeDocumentRevision> listVisibleRevisions(Long documentId);

    /** 取修订正文（先校验可见性，审计钩子 action=content）。 */
    String getContent(Long revisionId);

    /** 取修订源文件（先校验可见性，审计钩子 action=source）。 */
    AttachmentService.RawAttachment getSource(Long revisionId);
}
