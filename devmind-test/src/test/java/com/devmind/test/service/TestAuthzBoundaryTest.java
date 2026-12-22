package com.devmind.test.service;

import com.devmind.common.authz.AuthorizationDecision;
import com.devmind.common.authz.AuthorizationException;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.ReasonCodes;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.project.authz.ProjectQueryScope;
import com.devmind.test.dto.CreateTestRunRequest;
import com.devmind.test.model.TestPlanRunEntity;
import com.devmind.test.model.TestSuiteEntity;
import com.devmind.test.repo.TestCaseRepository;
import com.devmind.test.repo.TestCaseResultRepository;
import com.devmind.test.repo.TestPlanRunRepository;
import com.devmind.test.repo.TestRunRepository;
import com.devmind.test.repo.TestSuiteRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * CAP-108 M2 测试域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 实例读按实体真实 projectId 委托 test.read；创建运行挂 test.run @project；
 * 方案运行取消挂 test.plan.run；全局运行历史按可读项目集合下推过滤；
 * 无上下文不触发授权（软边界）；拒绝即 404 语义。
 * 引擎拒绝矩阵由 CoreAuthorizationServiceTest 覆盖，此处只钉「测试服务调用了正确的判定」。
 */
class TestAuthzBoundaryTest {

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

    private static TestSuiteEntity suite(Long id, String projectId) {
        TestSuiteEntity s = new TestSuiteEntity();
        s.setId(id);
        s.setProjectId(projectId);
        s.setKind("api");
        s.setReviewStatus(TestSuiteEntity.APPROVED);
        return s;
    }

    private static TestSuiteService newSuiteService(TestSuiteRepository suiteRepo, TestCaseRepository caseRepo,
                                                    AuthorizationService authz) {
        return new TestSuiteService(suiteRepo, caseRepo, null, null, null,
                null, null, new ObjectMapper(), authz);
    }

    private static TestRunService newRunService(TestRunRepository repo, TestCaseResultRepository resultRepo,
                                                TestSuiteRepository suiteRepo, AuthorizationService authz,
                                                ProjectQueryScope queryScope) {
        return new TestRunService(repo, resultRepo, null, suiteRepo,
                mock(com.devmind.project.ProjectService.class), mock(com.devmind.project.WorkItemService.class),
                null, null, null, null, null, null, new ObjectMapper(), null,
                mock(com.devmind.auth.IdentityService.class), null, null, null, null,
                mock(com.devmind.common.audit.AuditService.class), Duration.ofHours(2), authz, queryScope);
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
    void 套件实例读按真实项目归属委托判定() {
        TestSuiteEntity s = suite(1L, "prv");
        TestSuiteRepository suiteRepo = proxy(TestSuiteRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(s);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        TestCaseRepository caseRepo = proxy(TestCaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findBySuiteIdOrderBySortAsc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        TestSuiteService service = newSuiteService(suiteRepo, caseRepo, authz);

        try (var ignored = userContext()) {
            service.getSuite(1L);
        }
        assertEquals(List.of("test.read @prv"), authz.calls);
    }

    @Test
    void 项目套件列表挂项目级读判定() {
        TestSuiteRepository suiteRepo = proxy(TestSuiteRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectIdOrderByCreatedAtDesc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        TestSuiteService service = newSuiteService(suiteRepo, null, authz);

        try (var ignored = userContext()) {
            service.list("pub");
        }
        assertEquals(List.of("test.read @pub"), authz.calls);
    }

    @Test
    void 创建运行挂项目级写判定() {
        TestSuiteEntity s = suite(7L, "prv");
        TestRunRepository repo = proxy(TestRunRepository.class, (p, m, args) -> switch (m.getName()) {
            case "save" -> args[0];
            default -> throw new UnsupportedOperationException(m.getName());
        });
        TestCaseResultRepository resultRepo = proxy(TestCaseResultRepository.class, (p, m, args) ->
                switch (m.getName()) {
                    case "findByRunIdOrderBySortAsc" -> List.of();
                    default -> throw new UnsupportedOperationException(m.getName());
                });
        TestSuiteRepository suiteRepo = proxy(TestSuiteRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(s);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        TestRunService service = newRunService(repo, resultRepo, suiteRepo, authz, null);

        try (var ignored = userContext()) {
            service.create(new CreateTestRunRequest("prv", null, List.of(7L), null, null, null, null));
        }
        assertEquals(List.of("test.run @prv"), authz.calls);
    }

    @Test
    void 方案运行取消先判定再报状态冲突() {
        TestPlanRunEntity pr = new TestPlanRunEntity();
        pr.setId(9L);
        pr.setProjectId("prv");
        pr.setStatus(TestPlanRunEntity.SUCCESS);
        TestPlanRunRepository repo = proxy(TestPlanRunRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(pr);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        TestPlanRunService service = new TestPlanRunService(repo, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null,
                new ObjectMapper(), Duration.ofHours(2), authz);

        try (var ignored = userContext()) {
            DevMindException e = assertThrows(DevMindException.class, () -> service.cancel(9L));
            assertEquals(ErrorCode.CONFLICT, e.getErrorCode(), "终态方案运行取消报冲突");
        }
        assertEquals(List.of("test.plan.run @prv"), authz.calls, "先授权后业务校验");
    }

    @Test
    void 全局运行历史按可读项目集合下推() {
        TestRunRepository repo = proxy(TestRunRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findByProjectIdInAndPlanRunIdIsNullOrderByCreatedAtDesc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        ProjectQueryScope scope = new ProjectQueryScope(null, null, null) {
            @Override
            public Set<String> readableProjectIdsForCurrent() {
                return Set.of("pub");
            }
        };
        RecordingAuthz authz = new RecordingAuthz();
        TestRunService service = newRunService(repo, null, null, authz, scope);

        try (var ignored = userContext()) {
            assertTrue(service.history(null, null).isEmpty());
        }
        assertTrue(authz.calls.isEmpty(), "范围过滤不走 require");
    }

    @Test
    void 无上下文不触发授权() {
        TestSuiteEntity s = suite(1L, "prv");
        TestSuiteRepository suiteRepo = proxy(TestSuiteRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(s);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        TestCaseRepository caseRepo = proxy(TestCaseRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findBySuiteIdOrderBySortAsc" -> List.of();
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        TestSuiteService service = newSuiteService(suiteRepo, caseRepo, authz);

        service.getSuite(1L);
        assertTrue(authz.calls.isEmpty());
    }

    @Test
    void 授权拒绝即抛出404语义() {
        TestSuiteEntity s = suite(1L, "prv");
        TestSuiteRepository suiteRepo = proxy(TestSuiteRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(s);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        TestSuiteService service = newSuiteService(suiteRepo, null, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.getSuite(1L));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        }
    }
}
