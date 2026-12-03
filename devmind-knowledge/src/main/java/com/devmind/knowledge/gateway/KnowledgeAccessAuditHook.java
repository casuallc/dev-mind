package com.devmind.knowledge.gateway;

/**
 * 知识库访问审计钩子（CAP-117 FR-12）：M1 为 no-op 预留实现，M4 换真实现（访问日志/行为分析）。
 * 所有经 Gateway 的读都会回调，实现方不得抛异常打断读路径。
 */
public interface KnowledgeAccessAuditHook {

    /**
     * 一次可见文档访问。
     *
     * @param actor      操作者
     * @param documentId 文档 id
     * @param action     view / content / source
     */
    void onDocumentAccess(String actor, Long documentId, String action);
}
