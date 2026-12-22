package com.devmind.deploy.service;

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
import com.devmind.deploy.model.DeploymentEntity;
import com.devmind.deploy.repo.DeployConfigRepository;
import com.devmind.deploy.repo.DeploymentRepository;
import com.devmind.deploy.repo.DeploymentStepRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import tools.jackson.databind.json.JsonMapper;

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
 * CAP-108 M2 部署域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 实例读/执行/回滚/删除按部署真实 projectId 反查委托；项目历史挂 deploy.read @project；
 * 无上下文不触发授权（软边界）；拒绝即 404 语义。
 */
class DeployAuthzBoundaryTest {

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

    private static DeploymentEntity deployment(Long id, String projectId) {
        DeploymentEntity d = new DeploymentEntity();
        d.setId(id);
        d.setProjectId(projectId);
        d.setStatus(DeploymentEntity.SUCCESS);
        d.setCreatedAt(Instant.now());
        return d;
    }

    private static DeploymentService newService(DeploymentRepository repo, AuthorizationService authz) {
        DeploymentStepRepository stepRepo = proxy(DeploymentStepRepository.class,
                (p, m, args) -> List.of());
        DeployConfigService configService = new DeployConfigService(
                proxy(DeployConfigRepository.class, (p, m, args) -> null), JsonMapper.builder().build(), null);
        return new DeploymentService(repo, stepRepo, configService, null, null, null, null, null,
                null, null, JsonMapper.builder().build(), null, null, null, null, Duration.ofHours(2), authz);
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
    void 实例读与日志按部署真实项目归属委托判定() {
        DeploymentRepository repo = proxy(DeploymentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(deployment(1L, "prv"));
            case "delete" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        DeploymentService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.get(1L);
            service.logs(1L);
            service.delete(1L);
        }
        assertEquals(List.of("deploy.read @prv", "deploy.read @prv", "deploy.delete @prv"), authz.calls);
    }

    @Test
    void 执行确认回滚按部署真实项目归属委托判定() {
        DeploymentEntity d = deployment(1L, "prv");
        d.setStatus(DeploymentEntity.PLANNED);
        d.setConfirmed(true);
        DeploymentRepository repo = proxy(DeploymentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(d);
            case "save" -> args[0];
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        DeploymentService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.confirm(1L);
            // execute 会提交异步 run()：虚拟线程内 findById 命中同一实体随即返回（plan 空、无步骤），不影响断言
            service.execute(1L);
        }
        assertEquals(List.of("deploy.execute @prv", "deploy.execute @prv"), authz.calls);
    }

    @Test
    void 项目历史挂项目级读判定() {
        DeploymentRepository repo = proxy(DeploymentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectId" -> new PageImpl<>(List.of(), (Pageable) args[1], 0);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        DeploymentService service = newService(repo, authz);

        try (var ignored = userContext()) {
            service.history("pub", null, 0, 20);
        }
        assertEquals(List.of("deploy.read @pub"), authz.calls);
    }

    @Test
    void 无上下文不触发授权() {
        DeploymentRepository repo = proxy(DeploymentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(deployment(1L, "prv"));
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        DeploymentService service = newService(repo, authz);

        service.get(1L);
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 授权拒绝即抛出404语义() {
        DeploymentRepository repo = proxy(DeploymentRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(deployment(1L, "prv"));
            default -> throw new UnsupportedOperationException(m.getName());
        });
        DeploymentService service = newService(repo, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.get(1L));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        }
    }
}
