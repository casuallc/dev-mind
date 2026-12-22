package com.devmind.build.service;

import com.devmind.build.model.BuildEntity;
import com.devmind.build.repo.BuildRepository;
import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationException;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.ReasonCodes;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-108 M2 构建域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 实例读按构建真实 projectId 委托 build.read；项目历史挂 build.read @project；
 * 无上下文不触发授权（软边界）；拒绝即 404 语义。
 * 引擎拒绝矩阵由 CoreAuthorizationServiceTest 覆盖，此处只钉「构建服务调用了正确的判定」。
 */
class BuildAuthzBoundaryTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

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

    private static BuildEntity build(Long id, String projectId) {
        BuildEntity b = new BuildEntity();
        b.setId(id);
        b.setProjectId(projectId);
        b.setStatus(BuildEntity.SUCCESS);
        b.setCreatedAt(Instant.now());
        return b;
    }

    private static BuildService newService(BuildRepository repo, AuthorizationService authz) {
        return new BuildService(null, null, null, repo, null, null, null, null,
                null, null, null, null, null, null, null, Duration.ofHours(2), authz);
    }

    private static ExecutionContextHolder.Scope userContext() {
        return ExecutionContextHolder.set(
                ExecutionContext.builder(SubjectType.USER, "alice", ExecutionSource.WEB).build());
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    @Test
    void 实例详情与日志按构建真实项目归属委托判定() {
        BuildEntity b = build(1L, "prv");
        BuildRepository repo = proxy(BuildRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(b);
            case "delete" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        BuildService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.get(1L);
            service.logs(1L);
            service.delete(1L);
        }
        assertEquals(List.of("build.read @prv", "build.read @prv", "build.manage @prv"), authz.calls);
    }

    @Test
    void 项目历史挂项目级读判定() {
        BuildRepository repo = proxy(BuildRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectIdOrderByCreatedAtDesc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        BuildService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.history("pub", null);
        }
        assertEquals(List.of("build.read @pub"), authz.calls);
    }

    @Test
    void 无上下文不触发授权() {
        BuildEntity b = build(1L, "prv");
        BuildRepository repo = proxy(BuildRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(b);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        BuildService service = newService(repo, authz);

        service.get(1L);
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 授权拒绝即抛出404语义() {
        BuildEntity b = build(1L, "prv");
        BuildRepository repo = proxy(BuildRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(b);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        BuildService service = newService(repo, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.get(1L));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        }
    }
}
