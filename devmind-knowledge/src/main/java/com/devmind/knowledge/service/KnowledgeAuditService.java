package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeAccessAuditEntity;
import com.devmind.knowledge.repo.KnowledgeAccessAuditRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;

/** CAP-119 §7：访问审计。审计写失败不得阻断已授权的读，但必须留日志。 */
@Service
public class KnowledgeAuditService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAuditService.class);

    private final KnowledgeAccessAuditRepository repo;

    public KnowledgeAuditService(KnowledgeAccessAuditRepository repo) {
        this.repo = repo;
    }

    public void record(String actor, String resourceType, String resourceId, String action,
                       boolean allowed, String reason) {
        try {
            KnowledgeAccessAuditEntity e = new KnowledgeAccessAuditEntity();
            e.setActor(actor);
            e.setResourceType(resourceType);
            e.setResourceId(resourceId);
            e.setAction(action);
            e.setAllowed(allowed);
            e.setReason(reason);
            e.setCreatedAt(Instant.now());
            repo.save(e);
        } catch (RuntimeException e) {
            log.warn("知识访问审计写入失败: actor={} type={} id={} action={} allowed={} err={}",
                    actor, resourceType, resourceId, action, allowed, e.getMessage());
        }
    }
}
