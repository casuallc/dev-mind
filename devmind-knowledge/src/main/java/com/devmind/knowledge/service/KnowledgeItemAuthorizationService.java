package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeEvidenceEntity;
import com.devmind.knowledge.model.KnowledgeItemGrantEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeItemStatus;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeEvidenceRepository;
import com.devmind.knowledge.repo.KnowledgeItemGrantRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * CAP-119 FR-05/§7 条目级 ACL：
 * - 已发布（含归档）结论：结论授权或证据资料实时权限交集可读；证据读取仍需证据权限。
 * - 未发布：仅作者、审核人（任一证据资料 REVIEW/MANAGE）与 ADMIN 可见。
 * 全部检查失败关闭。
 */
@Service
public class KnowledgeItemAuthorizationService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeItemAuthorizationService.class);

    private final KnowledgeEvidenceRepository evidences;
    private final KnowledgeItemGrantRepository itemGrants;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository materialRevisions;
    private final KnowledgeAuthorizationService authorization;

    public KnowledgeItemAuthorizationService(KnowledgeEvidenceRepository evidences,
                                             KnowledgeItemGrantRepository itemGrants,
                                             KnowledgeMaterialRepository materials,
                                             KnowledgeMaterialRevisionRepository materialRevisions,
                                             KnowledgeAuthorizationService authorization) {
        this.evidences = evidences;
        this.itemGrants = itemGrants;
        this.materials = materials;
        this.materialRevisions = materialRevisions;
        this.authorization = authorization;
    }

    public boolean canRead(KnowledgeItemRevisionEntity revision) {
        if (revision == null) {
            return false;
        }
        try {
            if (isPublishedLike(revision)) {
                return conclusionGranted(revision) || evidenceReadable(revision);
            }
            return isAuthor(revision) || authorization.isAdmin() || isReviewerByEvidence(revision);
        } catch (RuntimeException e) {
            log.warn("条目读取权限检查失败，按拒绝处理: itemRevisionId={} errorType={}",
                    revision.getId(), e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * FR-21 SPI/异步路径：按指定操作者判定已发布结论读取权。仅覆盖已发布/归档口径
     * （结论授权或证据实时可读交集）；未发布内容不走此通道。
     */
    public boolean canReadAs(KnowledgeItemRevisionEntity revision, String username) {
        if (revision == null || !isPublishedLike(revision)) {
            return false;
        }
        try {
            return conclusionGrantedAs(revision, username)
                    || evidenceReadableAs(revision, username);
        } catch (RuntimeException e) {
            log.warn("条目读取权限检查失败，按拒绝处理: itemRevisionId={} actor={} errorType={}",
                    revision.getId(), username, e.getClass().getSimpleName());
            return false;
        }
    }

    /** FR-21 SPI 路径：按指定操作者判定证据可见性（作者/ADMIN/证据实时可读交集）。 */
    public boolean evidenceVisibleAs(KnowledgeItemRevisionEntity revision, String username) {
        if (revision == null) {
            return false;
        }
        try {
            return revision.getCreatedBy() != null && revision.getCreatedBy().equals(username)
                    || authorization.isAdminAs(username)
                    || evidenceReadableAs(revision, username);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 是否可读取证据与原文位置（结论授权不含证据）。 */
    public boolean canReadEvidence(KnowledgeItemRevisionEntity revision) {
        if (revision == null) {
            return false;
        }
        try {
            return isAuthor(revision) || authorization.isAdmin() || isReviewerByEvidence(revision)
                    || evidenceReadable(revision);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean canReview(KnowledgeItemRevisionEntity revision) {
        if (revision == null) {
            return false;
        }
        try {
            return authorization.isAdmin() || isReviewerByEvidence(revision);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean canEdit(KnowledgeItemRevisionEntity revision) {
        if (revision == null || !KnowledgeItemStatus.DRAFT.equals(revision.getStatus())) {
            return false;
        }
        return isAuthor(revision) || authorization.isAdmin();
    }

    public boolean isAuthor(KnowledgeItemRevisionEntity revision) {
        return revision != null && revision.getCreatedBy() != null
                && revision.getCreatedBy().equals(authorization.actor());
    }

    /** 是否有任一证据资料给当前用户 REVIEW/MANAGE。 */
    public boolean isReviewerByEvidence(KnowledgeItemRevisionEntity revision) {
        for (KnowledgeEvidenceEntity evidence : evidences.findByItemRevisionIdOrderByIdAsc(revision.getId())) {
            KnowledgeMaterialRevisionEntity materialRevision =
                    materialRevisions.findById(evidence.getMaterialRevisionId()).orElse(null);
            if (materialRevision == null) {
                continue;
            }
            KnowledgeMaterialEntity material =
                    materials.findById(materialRevision.getMaterialId()).orElse(null);
            if (authorization.canReviewMaterial(material)) {
                return true;
            }
        }
        return false;
    }

    /** 证据资料实时可读交集；无证据视为不可读。 */
    public boolean evidenceReadable(KnowledgeItemRevisionEntity revision) {
        List<KnowledgeEvidenceEntity> list = evidences.findByItemRevisionIdOrderByIdAsc(revision.getId());
        if (list.isEmpty()) {
            return false;
        }
        for (KnowledgeEvidenceEntity evidence : list) {
            if (!authorization.canReadRevision(evidence.getMaterialRevisionId())) {
                return false;
            }
        }
        return true;
    }

    /** 当前用户是否被授予该修订的结论读取权。 */
    public boolean conclusionGranted(KnowledgeItemRevisionEntity revision) {
        String actor = authorization.actor();
        for (KnowledgeItemGrantEntity grant : itemGrants
                .findByItemRevisionIdOrderByCreatedAtAsc(revision.getId())) {
            if (!KnowledgeItemGrantEntity.STATUS_ACTIVE.equals(grant.getStatus())) {
                continue;
            }
            if (subjectMatches(grant, actor, authorization.roleCode())) {
                return true;
            }
        }
        return false;
    }

    /** FR-21 SPI 路径：按指定操作者判定结论授权。 */
    private boolean conclusionGrantedAs(KnowledgeItemRevisionEntity revision, String username) {
        for (KnowledgeItemGrantEntity grant : itemGrants
                .findByItemRevisionIdOrderByCreatedAtAsc(revision.getId())) {
            if (!KnowledgeItemGrantEntity.STATUS_ACTIVE.equals(grant.getStatus())) {
                continue;
            }
            if (subjectMatches(grant, username, authorization.roleOf(username))) {
                return true;
            }
        }
        return false;
    }

    /** FR-21 SPI 路径：按指定操作者判定证据资料实时可读交集；无证据视为不可读。 */
    private boolean evidenceReadableAs(KnowledgeItemRevisionEntity revision, String username) {
        List<KnowledgeEvidenceEntity> list = evidences.findByItemRevisionIdOrderByIdAsc(revision.getId());
        if (list.isEmpty()) {
            return false;
        }
        for (KnowledgeEvidenceEntity evidence : list) {
            if (!authorization.canReadRevisionAs(evidence.getMaterialRevisionId(), username)) {
                return false;
            }
        }
        return true;
    }

    /** 证据是否已过期：证据指向的资料修订不是该资料的最新修订。 */
    public boolean evidenceStale(KnowledgeItemRevisionEntity revision) {
        for (KnowledgeEvidenceEntity evidence : evidences.findByItemRevisionIdOrderByIdAsc(revision.getId())) {
            KnowledgeMaterialRevisionEntity cited =
                    materialRevisions.findById(evidence.getMaterialRevisionId()).orElse(null);
            if (cited == null) {
                return true;
            }
            KnowledgeMaterialRevisionEntity latest = materialRevisions
                    .findFirstByMaterialIdOrderByRevisionNoDesc(cited.getMaterialId()).orElse(null);
            if (latest == null || !latest.getId().equals(cited.getId())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPublishedLike(KnowledgeItemRevisionEntity revision) {
        return KnowledgeItemStatus.PUBLISHED.equals(revision.getStatus())
                || KnowledgeItemStatus.ARCHIVED.equals(revision.getStatus());
    }

    /** 条目结论授权的 USER/ROLE 主体匹配；DEPT/PROJECT 在 M0 无可靠数据源。 */
    private static boolean subjectMatches(KnowledgeItemGrantEntity grant, String actor, String role) {
        return switch (grant.getSubjectType()) {
            case KnowledgeMaterialGrantEntity.SUBJECT_USER -> actor != null && actor.equals(grant.getSubjectId());
            case KnowledgeMaterialGrantEntity.SUBJECT_ROLE -> role != null && role.equals(grant.getSubjectId());
            default -> false;
        };
    }
}
