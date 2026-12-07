package com.devmind.knowledge.service;

import com.devmind.common.attachment.AttachmentReadContext;
import com.devmind.common.attachment.AttachmentReferenceGuard;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * CAP-119 知识托管附件守卫。托管域标识 {@value #ID} 与接收网关写托管标记时一致。
 *
 * <p>读取只认「资料修订」引用：上下文必须携带 material-revision + revisionId，且修订确实
 * 引用该附件、当前用户对该资料有读权限。删除/改作用域仅允许已无修订引用的孤儿，历史
 * 引用仍在时一律 false。任何异常按拒绝处理，不因 ADMIN 或上传者绕过。</p>
 */
@Component
public class KnowledgeAttachmentGuard implements AttachmentReferenceGuard {

    public static final String ID = "knowledge";
    public static final String REFERENCE_REVISION = "material-revision";

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAttachmentGuard.class);

    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeAuthorizationService authorization;

    public KnowledgeAttachmentGuard(KnowledgeMaterialRevisionRepository revisions,
                                    KnowledgeMaterialRepository materials,
                                    KnowledgeAuthorizationService authorization) {
        this.revisions = revisions;
        this.materials = materials;
        this.authorization = authorization;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public boolean isManaged(String attachmentId) {
        try {
            return revisions.existsByAttachmentId(attachmentId);
        } catch (RuntimeException e) {
            // 判不了就按由本域守卫接管，后续鉴权继续失败关闭。
            log.warn("知识附件托管判定失败，按托管处理: attachmentId={} errorType={}",
                    attachmentId, e.getClass().getSimpleName());
            return true;
        }
    }

    @Override
    public boolean canRead(String attachmentId, AttachmentReadContext context) {
        try {
            if (context == null || !context.hasReference()
                    || !REFERENCE_REVISION.equals(context.referenceType())) {
                return false;
            }
            if (!context.actor().equals(authorization.actor())) {
                return false;
            }
            KnowledgeMaterialRevisionEntity revision = revisions.findById(context.referenceId()).orElse(null);
            if (revision == null || !attachmentId.equals(revision.getAttachmentId())) {
                return false;
            }
            KnowledgeMaterialEntity material = materials.findById(revision.getMaterialId()).orElse(null);
            return authorization.canReadMaterial(material);
        } catch (RuntimeException e) {
            log.warn("知识附件读取鉴权异常，拒绝: attachmentId={} actor={} errorType={}",
                    attachmentId, context == null ? null : context.actor(), e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean canDelete(String attachmentId) {
        return isOrphan(attachmentId);
    }

    @Override
    public boolean canChangeScope(String attachmentId) {
        return isOrphan(attachmentId);
    }

    private boolean isOrphan(String attachmentId) {
        try {
            return !revisions.existsByAttachmentId(attachmentId);
        } catch (RuntimeException e) {
            log.warn("知识附件引用检查失败，拒绝删除/改作用域: attachmentId={} errorType={}",
                    attachmentId, e.getClass().getSimpleName());
            return false;
        }
    }
}
