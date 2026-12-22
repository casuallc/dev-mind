package com.devmind.session.service;

import com.devmind.auth.authz.SubjectResolver;
import com.devmind.auth.model.RoleEntity;
import com.devmind.auth.model.UserEntity;
import com.devmind.auth.repo.RoleRepository;
import com.devmind.auth.repo.UserRepository;
import com.devmind.common.agent.runtime.SessionState;
import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationException;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.ReasonCodes;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.common.exception.ErrorCode;
import com.devmind.project.authz.ProjectQueryScope;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.repo.ProjectMemberRepository;
import com.devmind.project.repo.ProjectRepository;
import com.devmind.session.config.SessionProperties;
import com.devmind.session.dto.SessionPageView;
import com.devmind.session.model.SessionEntity;
import com.devmind.session.repo.SessionEventRepository;
import com.devmind.session.repo.SessionRepoRepository;
import com.devmind.session.repo.SessionRepository;
import com.devmind.session.runtime.SessionEventSaver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-108 M2 会话域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 实例读按会话真实 projectId 委托 session.read；全局列表有上下文时按可读范围过滤、
 * 无上下文不过滤（软边界）；显式项目授权拒绝即抛出（404 语义）。
 * 引擎自身的拒绝矩阵由 CoreAuthorizationServiceTest 覆盖，此处只钉「会话服务调用了正确的判定」。
 */
class SessionAuthzBoundaryTest {

    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    /** 记录调用的授权桩：require 放行并记录「操作 @项目」。 */
    static class RecordingAuthz implements AuthorizationService {
        final List<String> calls = new ArrayList<>();

        @Override
        public void require(String operationId, ResourceTarget target) {
            calls.add(operationId + " @" + target.projectId());
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.allow();
        }
    }

    /** 一律按 RESOURCE_HIDDEN 拒绝（对外 404）。 */
    static class DenyingAuthz implements AuthorizationService {
        @Override
        public void require(String operationId, ResourceTarget target) {
            throw AuthorizationException.from(
                    AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "项目不可见"), operationId);
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "项目不可见");
        }
    }

    private static SessionEntity session(String id, String projectId, String status, int createdSecondsAgo) {
        SessionEntity e = new SessionEntity();
        e.setId(id);
        e.setProjectId(projectId);
        e.setStatus(status);
        e.setTaskSpec("task " + id);
        e.setCreatedAt(BASE.plusSeconds(10_000L - createdSecondsAgo));
        e.setUpdatedAt(e.getCreatedAt());
        return e;
    }

    private static SessionRepository sessionRepo(Map<String, SessionEntity> store) {
        return proxy(SessionRepository.class, (p, m, args) -> {
            List<SessionEntity> all = store.values().stream()
                    .sorted(Comparator.comparing(SessionEntity::getCreatedAt).reversed())
                    .toList();
            return switch (m.getName()) {
                case "findById" -> Optional.ofNullable(store.get(args[0]));
                case "findByStatusInOrderByCreatedAtDesc" -> all.stream()
                        .filter(e -> ((Collection<?>) args[0]).contains(e.getStatus()))
                        .toList();
                case "findByStatusOrderByCreatedAtDesc" -> {
                    List<SessionEntity> r = all.stream().filter(e -> args[0].equals(e.getStatus())).toList();
                    yield args.length > 1 ? slice(r, (Pageable) args[1]) : r;
                }
                case "findByProjectIdOrderByCreatedAtDesc" -> {
                    List<SessionEntity> r = all.stream().filter(e -> args[0].equals(e.getProjectId())).toList();
                    yield args.length > 1 ? slice(r, (Pageable) args[1]) : r;
                }
                case "findByProjectIdAndStatusOrderByCreatedAtDesc" -> slice(all.stream()
                        .filter(e -> args[0].equals(e.getProjectId()) && args[1].equals(e.getStatus()))
                        .toList(), (Pageable) args[2]);
                case "findByWorkItemIdOrderByCreatedAtDesc" -> {
                    List<SessionEntity> r = all.stream()
                            .filter(e -> Objects.equals(args[0], e.getWorkItemId())).toList();
                    yield args.length > 1 ? slice(r, (Pageable) args[1]) : r;
                }
                case "findByRequirementIdOrderByCreatedAtDesc" -> {
                    List<SessionEntity> r = all.stream()
                            .filter(e -> Objects.equals(args[0], e.getRequirementId())).toList();
                    yield args.length > 1 ? slice(r, (Pageable) args[1]) : r;
                }
                case "search" -> {
                    String kw = ((String) args[1]).toLowerCase();
                    List<SessionEntity> r = all.stream()
                            .filter(e -> args[0] == null || args[0].equals(e.getProjectId()))
                            .filter(e -> e.getId().toLowerCase().contains(kw)
                                    || (e.getTaskSpec() != null && e.getTaskSpec().toLowerCase().contains(kw))
                                    || (e.getSummary() != null && e.getSummary().toLowerCase().contains(kw)))
                            .toList();
                    yield args.length > 2 ? slice(r, (Pageable) args[2]) : r;
                }
                case "findAll" -> args == null || args.length == 0 ? new ArrayList<>(all)
                        : new PageImpl<>(slice(all, (Pageable) args[0]), (Pageable) args[0], all.size());
                default -> throw new UnsupportedOperationException(m.getName());
            };
        });
    }

    private static List<SessionEntity> slice(List<SessionEntity> sorted, Pageable p) {
        int from = (int) Math.min(p.getOffset(), sorted.size());
        int to = Math.min(from + p.getPageSize(), sorted.size());
        return sorted.subList(from, to);
    }

    /** pub=PUBLIC、prv=PRIVATE；alice 为活跃 DEVELOPER 且无任何成员行 → 可读范围 = {pub}。 */
    private static ProjectQueryScope queryScope() {
        ProjectEntity pub = new ProjectEntity();
        pub.setId("pub");
        pub.setVisibility(ProjectEntity.VISIBILITY_PUBLIC);
        ProjectEntity prv = new ProjectEntity();
        prv.setId("prv");
        prv.setVisibility(ProjectEntity.VISIBILITY_PRIVATE);
        ProjectRepository projectRepo = proxy(ProjectRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findAll" -> List.of(pub, prv);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        ProjectMemberRepository memberRepo = proxy(ProjectMemberRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findProjectIdsByUserId" -> new HashSet<String>();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        UserEntity alice = new UserEntity();
        alice.setId("id-alice");
        alice.setUsername("alice");
        alice.setRole("DEVELOPER");
        RoleEntity developer = new RoleEntity();
        developer.setCode("DEVELOPER");
        developer.setBaseRole("DEVELOPER");
        SubjectResolver subjects = new SubjectResolver(
                proxy(UserRepository.class, (p, m, args) -> switch (m.getName()) {
                    case "findByUsername" -> "alice".equals(args[0]) ? Optional.of(alice) : Optional.empty();
                    default -> throw new UnsupportedOperationException(m.getName());
                }),
                proxy(RoleRepository.class, (p, m, args) -> switch (m.getName()) {
                    case "findById" -> "DEVELOPER".equals(args[0]) ? Optional.of(developer) : Optional.empty();
                    default -> throw new UnsupportedOperationException(m.getName());
                }));
        return new ProjectQueryScope(projectRepo, memberRepo, subjects);
    }

    private static SessionManagerService newService(Map<String, SessionEntity> store,
                                                    AuthorizationService authz,
                                                    ProjectQueryScope queryScope) {
        SessionRepository repo = sessionRepo(store);
        SessionRepoRepository sessionRepoRepo = proxy(SessionRepoRepository.class,
                (p, m, args) -> List.of());
        SessionEventRepository eventRepo = proxy(SessionEventRepository.class, (p, m, args) ->
                "saveAll".equals(m.getName()) ? args[0] : null);
        SessionProperties props = new SessionProperties();
        SessionEventSaver saver = new SessionEventSaver(eventRepo, props, JsonMapper.builder().build());
        var connectorProvider = proxy(org.springframework.beans.factory.ObjectProvider.class,
                (p, m, args) -> null);
        return new SessionManagerService(null, null, null, null, null, null, null,
                e -> { }, new DomainEventPublisher(msg -> { }),
                repo, eventRepo, null, sessionRepoRepo, null, saver, props, JsonMapper.builder().build(),
                connectorProvider, null, null, null, null, null, null, null, null, authz, queryScope);
    }

    private static Map<String, SessionEntity> storeOf(SessionEntity... sessions) {
        Map<String, SessionEntity> store = new LinkedHashMap<>();
        for (SessionEntity e : sessions) {
            store.put(e.getId(), e);
        }
        return store;
    }

    private static ExecutionContextHolder.Scope aliceContext() {
        return ExecutionContextHolder.set(
                ExecutionContext.builder(SubjectType.USER, "alice", ExecutionSource.WEB).build());
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    @Test
    void 无上下文全局列表不过滤且不触发授权() {
        RecordingAuthz authz = new RecordingAuthz();
        SessionManagerService service = newService(storeOf(
                session("s-pub", "pub", "DONE", 1),
                session("s-prv", "prv", "DONE", 2)), authz, queryScope());

        SessionPageView page = service.listPage(null, null, null, null, null, 10, 0);
        assertEquals(Set.of("s-pub", "s-prv"),
                new HashSet<>(page.items().stream().map(v -> v.id()).toList()));
        assertTrue(authz.calls.isEmpty(), "无上下文（内部异步）不触发授权");
    }

    @Test
    void 有上下文全局列表按可读范围过滤() {
        RecordingAuthz authz = new RecordingAuthz();
        SessionManagerService service = newService(storeOf(
                session("s-pub", "pub", "DONE", 1),
                session("s-prv", "prv", "DONE", 2),
                session("s-prv-running", "prv", SessionState.RUNNING.name(), 999)), authz, queryScope());

        try (var ignored = aliceContext()) {
            SessionPageView page = service.listPage(null, null, null, null, null, 10, 0);
            assertEquals(List.of("s-pub"), page.items().stream().map(v -> v.id()).toList(),
                    "PRIVATE 项目会话（含活跃合并）被过滤");

            List<com.devmind.session.dto.SessionView> all = service.list(null, null, null, null);
            assertEquals(List.of("s-pub"), all.stream().map(v -> v.id()).toList());
        }
    }

    @Test
    void 实例详情按会话真实项目归属委托判定() {
        RecordingAuthz authz = new RecordingAuthz();
        SessionManagerService service = newService(storeOf(
                session("s-prv", "prv", "DONE", 1)), authz, queryScope());

        try (var ignored = aliceContext()) {
            service.get("s-prv");
            assertEquals(List.of("session.read @prv"), authz.calls);
        }
    }

    @Test
    void 无上下文实例详情不触发授权() {
        RecordingAuthz authz = new RecordingAuthz();
        SessionManagerService service = newService(storeOf(
                session("s-prv", "prv", "DONE", 1)), authz, queryScope());

        service.get("s-prv");
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 显式项目授权拒绝即抛出404语义() {
        SessionManagerService service = newService(storeOf(
                session("s-prv", "prv", "DONE", 1)), new DenyingAuthz(), queryScope());

        try (var ignored = aliceContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class,
                    () -> service.listPage(null, "prv", null, null, null, 10, 0));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");

            assertThrows(AuthorizationException.class, () -> service.get("s-prv"));
        }
    }
}
