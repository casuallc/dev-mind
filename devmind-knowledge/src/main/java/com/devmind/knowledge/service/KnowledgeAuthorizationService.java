package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.auth.menu.MenuPermissionService;
import com.devmind.auth.model.UserEntity;
import com.devmind.common.project.ProjectAccessChecker;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeMaterialGrantEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.repo.KnowledgeMaterialGrantRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * CAP-119 §7 资料级 ACL：来源/资料授权、维护人、项目可见性取交集，缺省拒绝。
 * 与平台 ProjectAccessChecker 的「缺席=不过滤」约定相反：知识数据在检查器缺席时
 * 仍拒绝项目范围，仅 ADMIN/维护人/显式授权可读。
 */
@Service
public class KnowledgeAuthorizationService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeAuthorizationService.class);

    private final IdentityService identityService;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeMaterialGrantRepository grants;
    private final ObjectProvider<ProjectAccessChecker> projectChecker;
    private final MenuPermissionService menus;

    public KnowledgeAuthorizationService(IdentityService identityService,
                                         KnowledgeMaterialRepository materials,
                                         KnowledgeMaterialRevisionRepository revisions,
                                         KnowledgeMaterialGrantRepository grants,
                                         ObjectProvider<ProjectAccessChecker> projectChecker,
                                         MenuPermissionService menus) {
        this.identityService = identityService;
        this.materials = materials;
        this.revisions = revisions;
        this.grants = grants;
        this.projectChecker = projectChecker;
        this.menus = menus;
    }

    public String actor() {
        return identityService.currentActor();
    }

    public boolean isAdmin() {
        try {
            return identityService.currentUser()
                    .map(u -> UserEntity.ROLE_ADMIN.equals(u.getRole()))
                    .orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 按指定操作者判定 ADMIN（SPI/异步路径无请求上下文，FR-21）。 */
    public boolean isAdminAs(String username) {
        return permissions(username).admin();
    }

    /**
     * FR-23：是否持有分析管理授权（admin.knowledge.action.manage-analysis 权限节点），
     * 与 API 权限过滤器同口径（ADMIN 角色在 {@link MenuPermissionService#hasAnyGrant} 内短路）。
     */
    public boolean canManageAnalysis() {
        try {
            String roleCode = identityService.currentUser().map(UserEntity::getRoleCode).orElse(null);
            return menus.hasAnyGrant(roleCode, List.of("admin.knowledge.action.manage-analysis"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * CAP-122 FR-05：是否持有贡献授权（admin.knowledge.action.contribute 权限节点），
     * 总结回流收集走统一网关前的服务层收口，与 API 权限过滤器同口径。
     */
    public boolean canContribute() {
        try {
            String roleCode = identityService.currentUser().map(UserEntity::getRoleCode).orElse(null);
            return menus.hasAnyGrant(roleCode, List.of("admin.knowledge.action.contribute"));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 按指定操作者取角色编码（SPI/异步路径，FR-21）。 */
    public String roleOf(String username) {
        return permissions(username).role();
    }

    public boolean canReadMaterial(KnowledgeMaterialEntity material) {
        return canReadMaterial(material, permissions(actor()));
    }

    /**
     * 按指定操作者判定读权限。异步分析线程没有请求上下文（currentActor 恒为 local），
     * FR-14 的读取前/落库前校验必须用任务发起人 {@code created_by} 复原权限。
     */
    public boolean canReadMaterialAs(KnowledgeMaterialEntity material, String username) {
        return canReadMaterial(material, permissions(username));
    }

    public boolean canReadRevision(String revisionId) {
        return canReadRevisionAs(revisionId, actor());
    }

    public boolean canReadRevisionAs(String revisionId, String username) {
        return revisions.findById(revisionId)
                .flatMap(r -> materials.findById(r.getMaterialId()))
                .map(m -> canReadMaterialAs(m, username))
                .orElse(false);
    }

    public boolean canReviewMaterial(KnowledgeMaterialEntity material) {
        if (material == null) {
            return false;
        }
        if (isAdmin() || actor().equals(material.getMaintainer())) {
            return true;
        }
        return grants.findByMaterialId(material.getId()).stream()
                .anyMatch(g -> isCurrentSubject(g) && isReview(g.getPermission()));
    }

    public boolean canManageMaterial(KnowledgeMaterialEntity material) {
        if (material == null) {
            return false;
        }
        if (isAdmin() || actor().equals(material.getMaintainer())) {
            return true;
        }
        return grants.findByMaterialId(material.getId()).stream()
                .anyMatch(g -> isCurrentSubject(g) && KnowledgeMaterialGrantEntity.PERMISSION_MANAGE.equals(g.getPermission()));
    }

    private boolean canReadMaterial(KnowledgeMaterialEntity material, UserPermissions permissions) {
        if (material == null) {
            return false;
        }
        if (permissions.admin() || permissions.actor().equals(material.getMaintainer())) {
            return true;
        }
        List<KnowledgeMaterialGrantEntity> materialGrants = grants.findByMaterialId(material.getId());
        for (KnowledgeMaterialGrantEntity g : materialGrants) {
            if (!isSubject(g, permissions)) {
                continue;
            }
            if (KnowledgeMaterialGrantEntity.SUBJECT_PROJECT.equals(g.getSubjectType())
                    && !projectReadable(g.getSubjectId(), permissions.actor())) {
                continue;
            }
            return true;
        }
        return KnowledgeMaterialEntity.ACCESS_PROJECT.equals(material.getAccessMode())
                && projectReadable(material.getProjectId(), permissions.actor());
    }

    /** 项目范围：检查器缺席或异常一律拒绝（知识数据 fail-closed）。 */
    private boolean projectReadable(String projectId, String username) {
        if (projectId == null || projectId.isBlank()) {
            return false;
        }
        try {
            ProjectAccessChecker checker = projectChecker.getIfAvailable();
            return checker != null && checker.canRead(username, projectId);
        } catch (RuntimeException e) {
            log.warn("项目可见性检查失败，按拒绝处理: projectId={} actor={} errorType={}",
                    projectId, username, e.getClass().getSimpleName());
            return false;
        }
    }

    private UserPermissions permissions(String username) {
        String actor = username == null ? "" : username;
        try {
            Optional<UserEntity> user = identityService.user(actor);
            return new UserPermissions(actor,
                    user.map(u -> UserEntity.ROLE_ADMIN.equals(u.getRole())).orElse(false),
                    user.map(UserEntity::getRole).orElse(null));
        } catch (RuntimeException e) {
            return new UserPermissions(actor, false, null);
        }
    }

    private boolean isSubject(KnowledgeMaterialGrantEntity grant, UserPermissions permissions) {
        return switch (grant.getSubjectType()) {
            case KnowledgeMaterialGrantEntity.SUBJECT_USER ->
                    permissions.actor().equals(grant.getSubjectId());
            case KnowledgeMaterialGrantEntity.SUBJECT_ROLE ->
                    permissions.role() != null && permissions.role().equals(grant.getSubjectId());
            // DEPT/PROJECT 主体需组织/项目成员数据；M0 无可靠实现，按不匹配处理。
            default -> false;
        };
    }

    public String roleCode() {
        try {
            return identityService.currentUser().map(UserEntity::getRole).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean isCurrentSubject(KnowledgeMaterialGrantEntity grant) {
        return isSubject(grant, permissions(actor()));
    }

    private static boolean isReview(String permission) {
        return KnowledgeMaterialGrantEntity.PERMISSION_REVIEW.equals(permission)
                || KnowledgeMaterialGrantEntity.PERMISSION_MANAGE.equals(permission);
    }

    /** 单次请求内复用 actor/admin/role，避免逐行查库。 */
    record UserPermissions(String actor, boolean admin, String role) {
    }
}
