package com.devmind.auth;

import com.devmind.auth.dto.CreateUserRequest;
import com.devmind.auth.dto.UpdateUserRequest;
import com.devmind.auth.dto.UserView;
import com.devmind.auth.model.RoleEntity;
import com.devmind.auth.model.UserEntity;
import com.devmind.auth.repo.RefreshTokenRepository;
import com.devmind.auth.repo.UserRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.project.ProjectMembershipAdmin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Sort;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/**
 * CAP-01 FR-06 用户管理（仅 ADMIN，过滤器链控制）。防锁死：不允许禁用/降级最后一个可登录 ADMIN，
 * 不允许禁用自己。
 */
@Service
public class UserAdminService {

    private static final Set<String> STATUSES = Set.of(UserEntity.STATUS_ACTIVE, UserEntity.STATUS_DISABLED);
    /** CAP-42 FR-07：username 作 runner 工作区目录名（与 RunnerWorkspace.SAFE_ID 同口径） */
    private static final java.util.regex.Pattern USERNAME_PATTERN =
            java.util.regex.Pattern.compile("[a-zA-Z0-9._-]+");
    /** 工作区保留目录名（GC/对账扫描桶 + 固定目录名），禁用防撞名；CAP-51 起加需求工作树桶 worktrees */
    private static final Set<String> RESERVED_WORKSPACE_DIRS =
            Set.of("main", "sessions", "builds", "_chat", "work", "worktrees");
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final Logger log = LoggerFactory.getLogger(UserAdminService.class);

    private final UserRepository userRepo;
    private final RefreshTokenRepository refreshTokenRepo;
    private final PasswordEncoder passwordEncoder;
    private final AuthService authService;
    private final RoleService roleService;
    /** CAP-62 FR-02：项目成员/归属清理钩子（project 模块实现，ObjectProvider 探测防反向依赖） */
    private final ObjectProvider<ProjectMembershipAdmin> membershipAdmin;

    public UserAdminService(UserRepository userRepo, RefreshTokenRepository refreshTokenRepo,
                            PasswordEncoder passwordEncoder, AuthService authService,
                            RoleService roleService, ObjectProvider<ProjectMembershipAdmin> membershipAdmin) {
        this.userRepo = userRepo;
        this.refreshTokenRepo = refreshTokenRepo;
        this.passwordEncoder = passwordEncoder;
        this.authService = authService;
        this.roleService = roleService;
        this.membershipAdmin = membershipAdmin;
    }

    public List<UserView> list() {
        return userRepo.findAll(Sort.by(Sort.Direction.DESC, "createdAt")).stream()
                .map(authService::toView).toList();
    }

    @Transactional
    public UserView create(CreateUserRequest req) {
        String username = req.username().trim();
        // CAP-42 FR-07：username 直接作 runner 工作区目录名（<projectId>/<username>/），
        // 建用户即约束字符集 + 排除 GC/对账扫描桶与固定目录保留名
        if (!USERNAME_PATTERN.matcher(username).matches() || RESERVED_WORKSPACE_DIRS.contains(username)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "用户名「" + username + "」不合法：需匹配 [a-zA-Z0-9._-] 且非保留名 "
                            + "main/sessions/builds/_chat/work/worktrees（用户名会作为 runner 工作区目录名）");
        }
        if (userRepo.findByUsername(username).isPresent()) {
            throw new DevMindException(ErrorCode.CONFLICT, "用户名已存在: " + username);
        }
        UserEntity u = new UserEntity();
        u.setId(shortId());
        u.setUsername(username);
        u.setDisplayName(req.displayName() == null || req.displayName().isBlank()
                ? username : req.displayName().trim());
        u.setDescription(trimToNull(req.description()));
        RoleEntity role = roleService.require(req.role());
        u.setRole(role.getBaseRole());
        u.setRoleCode(role.getCode());
        u.setStatus(UserEntity.STATUS_ACTIVE);
        u.setPasswordHash(passwordEncoder.encode(req.password()));
        u.setCreatedAt(Instant.now());
        return authService.toView(userRepo.save(u));
    }

    @Transactional
    public UserView update(String id, UpdateUserRequest req, String operator) {
        UserEntity u = require(id);
        if (req.displayName() != null && !req.displayName().isBlank()) {
            u.setDisplayName(req.displayName().trim());
        }
        if (req.description() != null) {
            u.setDescription(trimToNull(req.description()));
        }
        if (req.role() != null && !req.role().isBlank()) {
            RoleEntity role = roleService.require(req.role());
            guardLastAdmin(u, role.getBaseRole(), u.getStatus());
            u.setRole(role.getBaseRole());
            u.setRoleCode(role.getCode());
        }
        if (req.status() != null && !req.status().isBlank()) {
            String status = req.status().trim().toUpperCase();
            if (!STATUSES.contains(status)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "非法状态: " + status);
            }
            if (UserEntity.STATUS_DISABLED.equals(status) && u.getUsername().equals(operator)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "不能禁用当前登录账号");
            }
            guardLastAdmin(u, u.getRole(), status);
            u.setStatus(status);
        }
        return authService.toView(userRepo.save(u));
    }

    @Transactional
    public void resetPassword(String id, String newPassword) {
        UserEntity u = require(id);
        u.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepo.save(u);
    }

    /** 自助改密码：校验旧密码。 */
    @Transactional
    public void changePassword(String username, String oldPassword, String newPassword) {
        UserEntity u = userRepo.findByUsername(username)
                .orElseThrow(() -> new DevMindException(ErrorCode.UNAUTHORIZED, "用户不存在"));
        if (u.getPasswordHash() == null || !passwordEncoder.matches(oldPassword, u.getPasswordHash())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "原密码错误");
        }
        u.setPasswordHash(passwordEncoder.encode(newPassword));
        userRepo.save(u);
    }

    /** 删除用户：连带作废其全部 refresh token。护栏同 update：禁删系统身份 local、禁删自己、保留最后一个可登录 ADMIN。 */
    @Transactional
    public void delete(String id, String operator) {
        UserEntity u = require(id);
        if ("local".equals(u.getUsername())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "系统内置身份 local 不可删除");
        }
        if (u.getUsername().equals(operator)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不能删除当前登录账号");
        }
        if (isLoginAdmin(u) && !anotherLoginAdminExists(u)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "系统至少保留一个可用的 ADMIN 账号");
        }
        refreshTokenRepo.deleteByUserId(u.getId());
        userRepo.delete(u);
        // CAP-62 FR-02：清成员行 + 其名下 NORMAL 项目转让给删除操作人（同事务，失败随删除回滚）；
        // 模块缺席（无 project 实现）时跳过
        ProjectMembershipAdmin hook = membershipAdmin == null ? null : membershipAdmin.getIfAvailable();
        if (hook != null) {
            hook.onUserDeleted(u.getUsername(), operator);
            log.info("用户删除联动完成: user={} 项目归属兜底 -> {}", u.getUsername(), operator);
        }
    }

    private UserEntity require(String id) {
        return userRepo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "用户不存在: " + id));
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    /** 目标用户若正从「可登录 ADMIN」变成不是，要求系统里还剩另一个可登录 ADMIN */
    private void guardLastAdmin(UserEntity target, String newRole, String newStatus) {
        boolean wasLoginAdmin = isLoginAdmin(target);
        boolean willBeLoginAdmin = UserEntity.ROLE_ADMIN.equals(newRole)
                && target.getPasswordHash() != null && UserEntity.STATUS_ACTIVE.equals(newStatus);
        if (!wasLoginAdmin || willBeLoginAdmin) {
            return;
        }
        if (!anotherLoginAdminExists(target)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "系统至少保留一个可用的 ADMIN 账号");
        }
    }

    private boolean isLoginAdmin(UserEntity u) {
        return UserEntity.ROLE_ADMIN.equals(u.getRole()) && u.getPasswordHash() != null && u.isActive();
    }

    private boolean anotherLoginAdminExists(UserEntity target) {
        return userRepo.findAll().stream()
                .anyMatch(x -> !x.getId().equals(target.getId()) && isLoginAdmin(x));
    }

    private String shortId() {
        byte[] raw = new byte[8];
        RANDOM.nextBytes(raw);
        return HexFormat.of().formatHex(raw);
    }
}
