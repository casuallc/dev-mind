package com.devmind.knowledge.gateway;

import org.springframework.stereotype.Component;

/** M1 预留的 no-op 审计钩子（CAP-117 FR-12）：什么都不做，M4 换真实现时替换本 Bean。 */
@Component
public class NoOpKnowledgeAccessAuditHook implements KnowledgeAccessAuditHook {

    @Override
    public void onDocumentAccess(String actor, Long documentId, String action) {
        // no-op：M4 接入访问日志/行为分析
    }
}
