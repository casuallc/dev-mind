package com.devmind.release.service;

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
import com.devmind.release.model.ReleaseEntity;
import com.devmind.release.repo.ReleaseRepository;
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
 * CAP-108 M2 发版域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 实例读/删除按发版真实 projectId 反查委托；项目历史挂 release.read @project；
 * 无上下文不触发授权（软边界）；拒绝即 404 语义。
 */
class ReleaseAuthzBoundaryTest {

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

    private static ReleaseEntity release(Long id, String projectId) {
        ReleaseEntity r = new ReleaseEntity();
        r.setId(id);
        r.setProjectId(projectId);
        r.setReleaseVersion("1.0.0");
        r.setStatus(ReleaseEntity.SUCCESS);
        r.setCreatedAt(Instant.now());
        return r;
    }

    private static ReleaseService newService(ReleaseRepository repo, AuthorizationService authz) {
        return new ReleaseService(repo, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, Duration.ofHours(2), authz);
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
    void 实例读与日志按发版真实项目归属委托判定() {
        ReleaseRepository repo = proxy(ReleaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(release(1L, "prv"));
            case "delete" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        ReleaseService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.get(1L);
            service.logs(1L);
            service.delete(1L);
        }
        assertEquals(List.of("release.read @prv", "release.read @prv", "release.delete @prv"), authz.calls);
    }

    @Test
    void 项目历史挂项目级读判定() {
        ReleaseRepository repo = proxy(ReleaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectIdOrderByCreatedAtDesc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        ReleaseService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.history("pub", null);
        }
        assertEquals(List.of("release.read @pub"), authz.calls);
    }

    @Test
    void 无上下文不触发授权() {
        ReleaseRepository repo = proxy(ReleaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(release(1L, "prv"));
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        ReleaseService service = newService(repo, authz);

        service.get(1L);
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 授权拒绝即抛出404语义() {
        ReleaseRepository repo = proxy(ReleaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(release(1L, "prv"));
            default -> throw new UnsupportedOperationException(m.getName());
        });
        ReleaseService service = newService(repo, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.get(1L));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        }
    }
}
