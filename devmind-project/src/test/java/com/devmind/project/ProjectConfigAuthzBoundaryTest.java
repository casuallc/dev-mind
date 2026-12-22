package com.devmind.project;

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
import com.devmind.project.dto.ReleaseConfigRequest;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.repo.BuildStepRepository;
import com.devmind.project.repo.ProjectRepository;
import com.devmind.project.repo.ReleaseConfigRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-108 M2 托管配置端点授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 构建步骤（/projects/{id}/build-steps）挂 build.read/build.manage，
 * 发版配置（/projects/{id}/release-config）挂 release.read/release.config；
 * 无上下文不触发授权（软边界）；拒绝即 404 语义。
 */
class ProjectConfigAuthzBoundaryTest {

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

    private static ProjectEntity project(String id) {
        ProjectEntity e = new ProjectEntity();
        e.setId(id);
        return e;
    }

    private static ProjectRepository projectRepo() {
        return proxy(ProjectRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(project("p1"));
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static BuildStepRepository stepRepo() {
        return proxy(BuildStepRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectIdOrderBySortOrderAsc" -> List.of();
            case "deleteByProjectId" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static ReleaseConfigRepository releaseRepo() {
        return proxy(ReleaseConfigRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectId" -> Optional.empty();
            case "save" -> args[0];
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    private static ProjectService newService(AuthorizationService authz) {
        return new ProjectService(null, null, null, projectRepo(), null, stepRepo(), releaseRepo(),
                null, null, null, null, null, null, null, null, null, authz, null, null, null);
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
    void 构建步骤与发版配置按各自域操作委托判定() {
        RecordingAuthz authz = new RecordingAuthz();
        ProjectService service = newService(authz);

        try (var ignored = userContext()) {
            service.listBuildSteps("p1");
            service.replaceBuildSteps("p1", List.of());
            service.getReleaseConfig("p1");
            service.saveReleaseConfig("p1", new ReleaseConfigRequest(null, null, null, null, null));
        }
        assertEquals(List.of("build.read @p1", "build.manage @p1",
                "release.read @p1", "release.config @p1"), authz.calls);
    }

    @Test
    void 无上下文不触发授权() {
        RecordingAuthz authz = new RecordingAuthz();
        ProjectService service = newService(authz);

        service.listBuildSteps("p1");
        service.getReleaseConfig("p1");
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 授权拒绝即抛出404语义() {
        ProjectService service = newService(new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () ->
                    service.saveReleaseConfig("p1", new ReleaseConfigRequest(null, null, null, null, null)));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        }
    }
}
