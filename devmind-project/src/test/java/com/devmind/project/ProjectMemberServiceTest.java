package com.devmind.project;

import com.devmind.auth.IdentityService;
import com.devmind.auth.authz.SubjectResolver;
import com.devmind.auth.model.RoleEntity;
import com.devmind.auth.model.UserEntity;
import com.devmind.auth.repo.RoleRepository;
import com.devmind.auth.repo.UserRepository;
import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.event.DomainEvent;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.project.dto.ProjectMemberRequest;
import com.devmind.project.dto.ProjectMemberView;
import com.devmind.project.dto.VisibilityRequest;
import com.devmind.project.event.ProjectMembershipChangedEvent;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.model.ProjectMemberEntity;
import com.devmind.project.repo.ProjectMemberRepository;
import com.devmind.project.repo.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-62 FR-02 成员管理闭环：授权细化（OWNER/ADMIN）、增删/角色/转让/可见性规则、
 * 用户删除联动（SPI）、定向通知事件。无 Spring 上下文，repository 用 JDK 动态代理内存 fake。
 */
class ProjectMemberServiceTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    private final Map<String, ProjectEntity> projects = new HashMap<>();
    private final Map<String, ProjectMemberEntity> members = new LinkedHashMap<>(); // projectId@username
    private final Map<String, UserEntity> users = new HashMap<>();
    private final Map<String, RoleEntity> roles = new HashMap<>();
    private final List<DomainEvent> events = new ArrayList<>();

    private final ProjectRepository projectRepo = proxy(ProjectRepository.class, (p, m, args) ->
            switch (m.getName()) {
                case "findById" -> Optional.ofNullable(projects.get((String) args[0]));
                case "findByOwnerId" -> projects.values().stream()
                        .filter(e -> args[0].equals(e.getOwnerId())).toList();
                case "save" -> args[0];
                default -> throw new UnsupportedOperationException(m.getName());
            });
    private final ProjectMemberRepository memberRepo = proxy(ProjectMemberRepository.class, (p, m, args) ->
            switch (m.getName()) {
                case "existsByProjectIdAndUserId" -> members.containsKey(args[0] + "@" + args[1]);
                case "findByProjectIdAndUserId" -> Optional.ofNullable(members.get(args[0] + "@" + args[1]));
                case "findByProjectId" -> members.values().stream()
                        .filter(e -> e.getProjectId().equals(args[0])).toList();
                case "save" -> {
                    ProjectMemberEntity e = (ProjectMemberEntity) args[0];
                    members.put(e.getProjectId() + "@" + e.getUserId(), e);
                    yield e;
                }
                case "delete" -> {
                    ProjectMemberEntity e = (ProjectMemberEntity) args[0];
                    members.remove(e.getProjectId() + "@" + e.getUserId());
                    yield null;
                }
                case "deleteByUserId" -> {
                    members.values().removeIf(e -> e.getUserId().equals(args[0]));
                    yield null;
                }
                default -> throw new UnsupportedOperationException(m.getName());
            });
    private final UserRepository userRepo = proxy(UserRepository.class, (p, m, args) ->
            switch (m.getName()) {
                case "findByUsername" -> Optional.ofNullable(users.get((String) args[0]));
                default -> throw new UnsupportedOperationException(m.getName());
            });
    private final RoleRepository roleRepo = proxy(RoleRepository.class, (p, m, args) ->
            switch (m.getName()) {
                case "findById" -> Optional.ofNullable(roles.get((String) args[0]));
                default -> throw new UnsupportedOperationException(m.getName());
            });

    /** 放行引擎桩：操作 id 记录备查；引擎自身拒绝矩阵由 CoreAuthorizationServiceTest 覆盖。 */
    private final List<String> authzCalls = new ArrayList<>();
    private final AuthorizationService authz = new AuthorizationService() {
        @Override
        public void require(String operationId, ResourceTarget target) {
            authzCalls.add(operationId + " @" + target.projectId());
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.allow();
        }
    };

    private String currentActor = "alice";

    private final IdentityService identityService = new IdentityService(null, null, null) {
        @Override
        public String currentActor() {
            return currentActor;
        }

        @Override
        public Optional<UserEntity> user(String username) {
            return Optional.ofNullable(users.get(username));
        }
    };

    private final DomainEventPublisher publisher = new DomainEventPublisher(null) {
        @Override
        public void publish(DomainEvent event) {
            events.add(event);
        }
    };

    private final ProjectMemberService service = new ProjectMemberService(
            projectRepo, memberRepo, identityService, new SubjectResolver(userRepo, roleRepo),
            authz, publisher);

    @BeforeEach
    void setUp() {
        stubRole("ADMIN", "ADMIN");
        stubRole("DEVELOPER", "DEVELOPER");
        stubUser("alice", "DEVELOPER");
        stubUser("bob", "DEVELOPER");
        stubUser("carol", "DEVELOPER");
        stubUser("root", "ADMIN");
        stubProject("p1", ProjectEntity.KIND_NORMAL, ProjectEntity.VISIBILITY_PRIVATE, "alice");
        addMemberRow("p1", "alice", ProjectMemberEntity.ROLE_OWNER);
        addMemberRow("p1", "carol", ProjectMemberEntity.ROLE_MEMBER);
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    private void stubRole(String code, String baseRole) {
        RoleEntity r = new RoleEntity();
        r.setCode(code);
        r.setName(code);
        r.setBaseRole(baseRole);
        roles.put(code, r);
    }

    private void stubUser(String username, String roleCode) {
        UserEntity u = new UserEntity();
        u.setId("id-" + username);
        u.setUsername(username);
        u.setDisplayName("用户" + username);
        u.setRole(roleCode);
        u.setRoleCode(roleCode);
        u.setStatus(UserEntity.STATUS_ACTIVE);
        users.put(username, u);
    }

    private void stubProject(String id, String kind, String visibility, String owner) {
        ProjectEntity p = new ProjectEntity();
        p.setId(id);
        p.setName("项目" + id);
        p.setKind(kind);
        p.setVisibility(visibility);
        p.setOwnerId(owner);
        projects.put(id, p);
    }

    private void addMemberRow(String projectId, String username, String role) {
        ProjectMemberEntity m = new ProjectMemberEntity();
        m.setProjectId(projectId);
        m.setUserId(username);
        m.setProjectRole(role);
        m.setCreatedAt(Instant.now());
        members.put(projectId + "@" + username, m);
    }

    private void asUser(String username) {
        ExecutionContextHolder.clear();
        ExecutionContextHolder.set(ExecutionContext.builder(SubjectType.USER, username, ExecutionSource.WEB)
                .build());
        currentActor = username;
    }

    // ---------------- 授权细化 ----------------

    @Test
    void 项目OWNER可添加成员且发定向事件() {
        asUser("alice");
        ProjectMemberView v = service.add("p1", new ProjectMemberRequest("bob", null));
        assertEquals("bob", v.username());
        assertEquals(ProjectMemberEntity.ROLE_MEMBER, v.role());
        assertTrue(members.containsKey("p1@bob"));
        assertEquals(List.of("project.members.manage @p1"), authzCalls);
        assertEquals(1, events.size());
        ProjectMembershipChangedEvent e = (ProjectMembershipChangedEvent) events.get(0);
        assertEquals("bob", e.recipient());
        assertEquals("ADDED", e.changeType());
        assertEquals("p1", e.projectId());
    }

    @Test
    void 普通成员管理被拒绝403() {
        asUser("carol");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("bob", null)));
        assertEquals(ErrorCode.FORBIDDEN, e.getErrorCode());
        assertFalse(members.containsKey("p1@bob"));
    }

    @Test
    void 平台ADMIN非成员也可管理() {
        asUser("root");
        service.add("p1", new ProjectMemberRequest("bob", null));
        assertTrue(members.containsKey("p1@bob"));
    }

    @Test
    void 非成员非ADMIN管理被拒绝403() {
        asUser("bob");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.updateVisibility("p1", new VisibilityRequest("PUBLIC")));
        assertEquals(ErrorCode.FORBIDDEN, e.getErrorCode());
    }

    @Test
    void 无执行上下文管理操作拒绝() {
        ExecutionContextHolder.clear();
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("bob", null)));
        assertEquals(ErrorCode.UNAUTHORIZED, e.getErrorCode());
    }

    // ---------------- 成员规则 ----------------

    @Test
    void 显式指定OWNER角色拒绝() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("bob", "OWNER")));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    void 重复添加成员冲突() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("carol", null)));
        assertEquals(ErrorCode.CONFLICT, e.getErrorCode());
    }

    @Test
    void 添加不存在用户拒绝() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("ghost", null)));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    void 系统身份local不可登记() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.add("p1", new ProjectMemberRequest("local", null)));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    void 移除负责人拒绝须先转让() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.remove("p1", "alice"));
        assertEquals(ErrorCode.CONFLICT, e.getErrorCode());
    }

    @Test
    void 移除普通成员成功并发事件() {
        asUser("alice");
        service.remove("p1", "carol");
        assertFalse(members.containsKey("p1@carol"));
        ProjectMembershipChangedEvent e = (ProjectMembershipChangedEvent) events.get(0);
        assertEquals("carol", e.recipient());
        assertEquals("REMOVED", e.changeType());
    }

    @Test
    void 负责人角色不可经updateRole降级() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.updateRole("p1", "alice", new ProjectMemberRequest(null, "MEMBER")));
        assertEquals(ErrorCode.CONFLICT, e.getErrorCode());
    }

    // ---------------- 转让 ----------------

    @Test
    void 转让负责人_原OWNER降MEMBER_新OWNER行与ownerId同步() {
        asUser("alice");
        ProjectMemberView v = service.transferOwner("p1", "bob");
        assertEquals(ProjectMemberEntity.ROLE_OWNER, v.role());
        assertEquals(ProjectMemberEntity.ROLE_MEMBER, members.get("p1@alice").getProjectRole());
        assertEquals(ProjectMemberEntity.ROLE_OWNER, members.get("p1@bob").getProjectRole());
        assertEquals("bob", projects.get("p1").getOwnerId());
        ProjectMembershipChangedEvent e = (ProjectMembershipChangedEvent) events.get(0);
        assertEquals("OWNER_TRANSFERRED", e.changeType());
        assertEquals("bob", e.recipient());
    }

    @Test
    void 转让给非成员自动补成员行() {
        asUser("alice");
        service.transferOwner("p1", "bob");
        assertTrue(members.containsKey("p1@bob"));
    }

    @Test
    void 转让给当前负责人冲突() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.transferOwner("p1", "alice"));
        assertEquals(ErrorCode.CONFLICT, e.getErrorCode());
    }

    // ---------------- 可见性 ----------------

    @Test
    void 可见性切换() {
        asUser("alice");
        VisibilityRequest v = service.updateVisibility("p1", new VisibilityRequest("public"));
        assertEquals("PUBLIC", v.visibility());
        assertEquals("PUBLIC", projects.get("p1").getVisibility());
    }

    @Test
    void 可见性非法值拒绝() {
        asUser("alice");
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.updateVisibility("p1", new VisibilityRequest("SECRET")));
        assertEquals(ErrorCode.BAD_REQUEST, e.getErrorCode());
    }

    @Test
    void WORKLOG空间成员与可见性锁定() {
        stubProject("wl", ProjectEntity.KIND_WORKLOG, ProjectEntity.VISIBILITY_PRIVATE, "alice");
        addMemberRow("wl", "alice", ProjectMemberEntity.ROLE_OWNER);
        asUser("alice");
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(DevMindException.class,
                () -> service.add("wl", new ProjectMemberRequest("bob", null))).getErrorCode());
        assertEquals(ErrorCode.BAD_REQUEST, assertThrows(DevMindException.class,
                () -> service.updateVisibility("wl", new VisibilityRequest("PUBLIC"))).getErrorCode());
    }

    // ---------------- 用户删除联动 ----------------

    @Test
    void 用户删除联动_成员行清理_名下NORMAL项目转让给操作人_WORKLOG不转让() {
        stubProject("p2", ProjectEntity.KIND_NORMAL, ProjectEntity.VISIBILITY_PRIVATE, "bob");
        addMemberRow("p2", "bob", ProjectMemberEntity.ROLE_OWNER);
        stubProject("wl2", ProjectEntity.KIND_WORKLOG, ProjectEntity.VISIBILITY_PRIVATE, "bob");
        addMemberRow("wl2", "bob", ProjectMemberEntity.ROLE_OWNER);

        service.onUserDeleted("bob", "root");

        assertFalse(members.keySet().stream().anyMatch(k -> k.endsWith("@bob")));
        assertEquals("root", projects.get("p2").getOwnerId());
        assertEquals(ProjectMemberEntity.ROLE_OWNER, members.get("p2@root").getProjectRole());
        // WORKLOG 不转让：归主保持 bob（ADMIN 绕过语义兜底可读）
        assertEquals("bob", projects.get("wl2").getOwnerId());
        assertEquals("alice", projects.get("p1").getOwnerId());
    }

    @Test
    void 用户删除联动_兜底人已是成员则升为OWNER() {
        stubProject("p2", ProjectEntity.KIND_NORMAL, ProjectEntity.VISIBILITY_PRIVATE, "bob");
        addMemberRow("p2", "bob", ProjectMemberEntity.ROLE_OWNER);
        addMemberRow("p2", "root", ProjectMemberEntity.ROLE_MEMBER);

        service.onUserDeleted("bob", "root");

        assertEquals(ProjectMemberEntity.ROLE_OWNER, members.get("p2@root").getProjectRole());
    }

    // ---------------- 查询 ----------------

    @Test
    void 成员列表经引擎读判定且带展示名() {
        asUser("carol");
        List<ProjectMemberView> list = service.list("p1");
        assertEquals(2, list.size());
        assertEquals("用户alice", list.stream().filter(v -> v.username().equals("alice"))
                .findFirst().orElseThrow().displayName());
        assertEquals(List.of("project.members.read @p1"), authzCalls);
    }
}
