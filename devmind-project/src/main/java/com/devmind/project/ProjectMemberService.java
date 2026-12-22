package com.devmind.project;

import com.devmind.auth.IdentityService;
import com.devmind.auth.authz.SubjectResolver;
import com.devmind.auth.model.UserEntity;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.project.ProjectMembershipAdmin;
import com.devmind.project.dto.ProjectMemberRequest;
import com.devmind.project.dto.ProjectMemberView;
import com.devmind.project.dto.VisibilityRequest;
import com.devmind.project.event.ProjectMembershipChangedEvent;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.model.ProjectMemberEntity;
import com.devmind.project.repo.ProjectMemberRepository;
import com.devmind.project.repo.ProjectRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * CAP-62 FR-02 项目成员管理闭环：成员增删/角色变更/负责人转让/可见性切换 + 用户删除联动。
 *
 * <p>授权两层：引擎 {@code project.members.manage}（WRITE 角色底线 + manage-members ACTION +
 * PROJECT_WRITE 策略=项目成员）之后，Service 内再细化为「项目 OWNER 或平台 ADMIN/SYSTEM」——
 * 资源策略只能判「项目可写」，OWNER 限定无法表达在策略里。</p>
 *
 * <p>WORKLOG 空间锁定：成员恒唯一（归属用户）、可见性恒 PRIVATE，一切管理操作拒绝。</p>
 *
 * <p>成员变更（加/删/角色/转让）发 {@link ProjectMembershipChangedEvent} 定向站内信给当事人。</p>
 */
@Service
public class ProjectMemberService implements ProjectMembershipAdmin {

    private static final Logger log = LoggerFactory.getLogger(ProjectMemberService.class);

    private final ProjectRepository projectRepo;
    private final ProjectMemberRepository memberRepo;
    private final IdentityService identityService;
    private final SubjectResolver subjectResolver;
    private final AuthorizationService authz;
    private final DomainEventPublisher eventPublisher;

    public ProjectMemberService(ProjectRepository projectRepo,
                                ProjectMemberRepository memberRepo,
                                IdentityService identityService,
                                SubjectResolver subjectResolver,
                                AuthorizationService authz,
                                DomainEventPublisher eventPublisher) {
        this.projectRepo = projectRepo;
        this.memberRepo = memberRepo;
        this.identityService = identityService;
        this.subjectResolver = subjectResolver;
        this.authz = authz;
        this.eventPublisher = eventPublisher;
    }

    // ---------------- 查询 ----------------

    /** 成员列表：项目可读即可见（成员构成不敏感）。 */
    public List<ProjectMemberView> list(String projectId) {
        authz.require("project.members.read", ResourceTarget.project(projectId));
        return memberRepo.findByProjectId(projectId).stream().map(this::toView).toList();
    }

    // ---------------- 成员增删/角色 ----------------

    /** 新增成员：仅 MEMBER 角色（OWNER 只能经转让产生）。 */
    public ProjectMemberView add(String projectId, ProjectMemberRequest req) {
        ProjectEntity p = requireManageableProject(projectId);
        String username = requireUsername(req.username());
        UserEntity user = requireActiveUser(username);
        String role = normalizeMemberRole(req.role());
        if (memberRepo.existsByProjectIdAndUserId(projectId, username)) {
            throw new DevMindException(ErrorCode.CONFLICT, "该用户已是项目成员: " + username);
        }
        ProjectMemberEntity m = newMemberRow(projectId, username, role, identityService.currentActor());
        memberRepo.save(m);
        log.info("项目成员已添加: projectId={} user={} role={} by={}", projectId, username, role, m.getCreatedBy());
        publishChanged(p, username, "ADDED", role);
        return toView(m);
    }

    /** 变更角色：仅可改为 MEMBER（OWNER 行不可在此降级，须先转让负责人）。 */
    public ProjectMemberView updateRole(String projectId, String username, ProjectMemberRequest req) {
        ProjectEntity p = requireManageableProject(projectId);
        String role = normalizeMemberRole(req.role());
        ProjectMemberEntity m = requireMember(projectId, username);
        if (ProjectMemberEntity.ROLE_OWNER.equals(m.getProjectRole())) {
            throw new DevMindException(ErrorCode.CONFLICT, "负责人角色不可在此变更，请使用负责人转让");
        }
        m.setProjectRole(role);
        memberRepo.save(m);
        log.info("项目成员角色已变更: projectId={} user={} role={}", projectId, username, role);
        publishChanged(p, username, "ROLE_CHANGED", role);
        return toView(m);
    }

    /** 移除成员：OWNER 不可直接移除（须先转让负责人）。 */
    public void remove(String projectId, String username) {
        ProjectEntity p = requireManageableProject(projectId);
        ProjectMemberEntity m = requireMember(projectId, username);
        if (ProjectMemberEntity.ROLE_OWNER.equals(m.getProjectRole())) {
            throw new DevMindException(ErrorCode.CONFLICT, "负责人不可直接移除，请先转让负责人");
        }
        memberRepo.delete(m);
        log.info("项目成员已移除: projectId={} user={} by={}", projectId, username, identityService.currentActor());
        publishChanged(p, username, "REMOVED", null);
    }

    /** 负责人转让：目标用户升 OWNER（非成员先补成员行），原 OWNER 降 MEMBER，projects.owner_id 同步。 */
    public ProjectMemberView transferOwner(String projectId, String newOwnerUsername) {
        ProjectEntity p = requireManageableProject(projectId);
        String target = requireUsername(newOwnerUsername);
        requireActiveUser(target);
        if (target.equals(p.getOwnerId())) {
            throw new DevMindException(ErrorCode.CONFLICT, "该用户已是项目负责人: " + target);
        }
        String oldOwner = p.getOwnerId();
        // 原 OWNER 行降 MEMBER（无行的历史项目跳过）
        if (oldOwner != null && !oldOwner.isBlank()) {
            memberRepo.findByProjectIdAndUserId(projectId, oldOwner)
                    .filter(m -> ProjectMemberEntity.ROLE_OWNER.equals(m.getProjectRole()))
                    .ifPresent(m -> {
                        m.setProjectRole(ProjectMemberEntity.ROLE_MEMBER);
                        memberRepo.save(m);
                    });
        }
        ProjectMemberEntity row = upsertMemberRole(projectId, target,
                ProjectMemberEntity.ROLE_OWNER, identityService.currentActor());
        p.setOwnerId(target);
        p.setUpdatedAt(Instant.now());
        projectRepo.save(p);
        log.info("项目负责人已转让: projectId={} {} -> {}", projectId, oldOwner, target);
        publishChanged(p, target, "OWNER_TRANSFERRED", ProjectMemberEntity.ROLE_OWNER);
        return toView(row);
    }

    // ---------------- 可见性 ----------------

    /** 可见性切换：PUBLIC / PRIVATE；WORKLOG 恒 PRIVATE 已被 requireManageableProject 拦截。 */
    public VisibilityRequest updateVisibility(String projectId, VisibilityRequest req) {
        ProjectEntity p = requireManageableProject(projectId);
        String v = req.visibility() == null ? "" : req.visibility().trim().toUpperCase(java.util.Locale.ROOT);
        if (!ProjectEntity.VISIBILITY_PUBLIC.equals(v) && !ProjectEntity.VISIBILITY_PRIVATE.equals(v)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "可见性仅支持 PUBLIC / PRIVATE: " + req.visibility());
        }
        p.setVisibility(v);
        p.setUpdatedAt(Instant.now());
        projectRepo.save(p);
        log.info("项目可见性已切换: projectId={} visibility={} by={}", projectId, v, identityService.currentActor());
        return new VisibilityRequest(v);
    }

    // ---------------- CAP-62 FR-02 用户删除联动（SPI） ----------------

    /**
     * 删除用户后：清掉其全部成员行；其作为 OWNER 的 NORMAL 项目转让给兜底归属人（删除操作人），
     * 兜底人补/升 OWNER 成员行。WORKLOG 空间不转让（runner 侧日志数据归属原用户目录），
     * 归主清空后由 ADMIN 绕过语义兜底可读。
     */
    @Override
    public void onUserDeleted(String username, String fallbackOwner) {
        if (username == null || username.isBlank()) {
            return;
        }
        String fallback = fallbackOwner == null || fallbackOwner.isBlank() ? "local" : fallbackOwner;
        memberRepo.deleteByUserId(username);
        for (ProjectEntity p : projectRepo.findByOwnerId(username)) {
            if (ProjectEntity.KIND_WORKLOG.equals(p.getKind())) {
                log.info("用户删除联动: WORKLOG 空间不转让 projectId={} 原归属={}", p.getId(), username);
                continue;
            }
            p.setOwnerId(fallback);
            p.setUpdatedAt(Instant.now());
            projectRepo.save(p);
            if (!"local".equals(fallback)) {
                upsertMemberRole(p.getId(), fallback, ProjectMemberEntity.ROLE_OWNER, "user-delete-hook");
            }
            log.info("用户删除联动: 项目 {} 归属 {} -> {}", p.getId(), username, fallback);
        }
    }

    // ---------------- 内部 ----------------

    /** 引擎判定 + OWNER/ADMIN 细化 + WORKLOG 锁定，返回项目实体。 */
    private ProjectEntity requireManageableProject(String projectId) {
        authz.require("project.members.manage", ResourceTarget.project(projectId));
        ProjectEntity p = projectRepo.findById(projectId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "项目不存在: " + projectId));
        if (ProjectEntity.KIND_WORKLOG.equals(p.getKind())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "工作日志空间的成员与可见性由系统管理（恒 PRIVATE、唯一成员 = 归属用户）");
        }
        ExecutionContext ctx = ExecutionContextHolder.current().orElse(null);
        if (ctx == null) {
            // 引擎在无上下文时已拒绝；此处兜底防御（内部调用不放开管理面）
            throw new DevMindException(ErrorCode.UNAUTHORIZED, "缺少可信执行上下文");
        }
        SubjectResolver.Resolution resolution = subjectResolver.resolve(ctx);
        if (resolution.resolved() && (resolution.subject().admin() || resolution.subject().system())) {
            return p;
        }
        boolean owner = memberRepo.findByProjectIdAndUserId(projectId, ctx.username())
                .map(m -> ProjectMemberEntity.ROLE_OWNER.equals(m.getProjectRole()))
                .orElse(false);
        if (!owner) {
            throw new DevMindException(ErrorCode.FORBIDDEN, "仅项目 OWNER 或平台 ADMIN 可管理成员/可见性/负责人");
        }
        return p;
    }

    private String requireUsername(String username) {
        String u = username == null ? "" : username.trim();
        if (u.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "username 必填");
        }
        if (IdentityService.LOCAL_USER.equals(u)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "系统身份 local 不可登记为项目成员");
        }
        return u;
    }

    private UserEntity requireActiveUser(String username) {
        UserEntity user = identityService.user(username)
                .orElseThrow(() -> new DevMindException(ErrorCode.BAD_REQUEST, "用户不存在: " + username));
        if (!user.isActive()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "账号已停用: " + username);
        }
        return user;
    }

    /** 成员角色入参归一：空 = MEMBER；显式 OWNER 拒绝（OWNER 只能经转让产生）。 */
    private String normalizeMemberRole(String role) {
        if (role == null || role.isBlank()) {
            return ProjectMemberEntity.ROLE_MEMBER;
        }
        String r = role.trim().toUpperCase(java.util.Locale.ROOT);
        if (ProjectMemberEntity.ROLE_OWNER.equals(r)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "OWNER 角色不可直接指定，请使用负责人转让");
        }
        if (!ProjectMemberEntity.ROLE_MEMBER.equals(r)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目角色仅支持 MEMBER: " + role);
        }
        return r;
    }

    private ProjectMemberEntity requireMember(String projectId, String username) {
        return memberRepo.findByProjectIdAndUserId(projectId, username)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "成员不存在: " + username));
    }

    /** 幂等 upsert 成员行并置角色（转让/删除联动共用）。 */
    private ProjectMemberEntity upsertMemberRole(String projectId, String username, String role, String createdBy) {
        Optional<ProjectMemberEntity> existing = memberRepo.findByProjectIdAndUserId(projectId, username);
        if (existing.isPresent()) {
            ProjectMemberEntity m = existing.get();
            m.setProjectRole(role);
            return memberRepo.save(m);
        }
        return memberRepo.save(newMemberRow(projectId, username, role, createdBy));
    }

    private ProjectMemberEntity newMemberRow(String projectId, String username, String role, String createdBy) {
        ProjectMemberEntity m = new ProjectMemberEntity();
        m.setProjectId(projectId);
        m.setUserId(username);
        m.setProjectRole(role);
        m.setCreatedAt(Instant.now());
        m.setCreatedBy(createdBy);
        return m;
    }

    private void publishChanged(ProjectEntity p, String affectedUser, String changeType, String newRole) {
        eventPublisher.publish(new ProjectMembershipChangedEvent(
                p.getId(), p.getName(), affectedUser, changeType, newRole,
                identityService.currentActor(), Instant.now()));
    }

    private ProjectMemberView toView(ProjectMemberEntity m) {
        String displayName = identityService.user(m.getUserId())
                .map(UserEntity::getDisplayName).orElse(m.getUserId());
        return new ProjectMemberView(m.getUserId(), displayName, m.getProjectRole(),
                m.getCreatedAt(), m.getCreatedBy());
    }
}
