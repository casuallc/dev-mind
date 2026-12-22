package com.devmind.flow;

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
import com.devmind.flow.dto.PublishOutputRequest;
import com.devmind.flow.verify.VerifyRunEntity;
import com.devmind.flow.verify.VerifyRunRepository;
import com.devmind.flow.verify.VerifyService;
import com.devmind.session.model.SessionEntity;
import com.devmind.session.repo.SessionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * CAP-108 M2 流程域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 规划/开发/起会话入口复用 session.create 判定、导入清单复用 work_item.create、产出推送复用
 * session.write（按会话真实归属项目）；verify 触发/列表/详情挂 verify.trigger/verify.read；
 * 无上下文不触发（软边界）；拒绝即 404 语义。
 *
 * <p>Recording 路径下 require 通过后方法会在 null 依赖上 NPE——测试捕获 NPE 后断言授权调用记录，
 * 这是有意为之（本测试只钉「入口调用了正确的判定」，业务逻辑由 RequirementFlowServiceTest 覆盖）。
 */
class FlowAuthzBoundaryTest {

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

    /** require 是用例方法第一行，deny 路径不会触达其余依赖，故全 null。 */
    private static RequirementFlowService newFlowService(SessionRepository sessionRepo,
                                                         AuthorizationService authz) {
        return new RequirementFlowService(null, null, null, null, null, sessionRepo, null, null,
                null, null, null, null, null, null, authz);
    }

    private static VerifyService newVerifyService(VerifyRunRepository runRepo, AuthorizationService authz) {
        return new VerifyService(runRepo, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, authz);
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
    void 规划开发起会话导入入口均先判定() {
        RequirementFlowService service = newFlowService(null, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class,
                    () -> service.startPlan("prv", "r1", null));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
            assertThrows(AuthorizationException.class, () -> service.startDev("prv", "r1"));
            assertThrows(AuthorizationException.class, () -> service.startWorkItemSession("prv", "w1"));
            assertThrows(AuthorizationException.class, () -> service.importWiPlan("prv", "r1", "[]"));
        }
    }

    @Test
    void 入口判定操作与项目传参正确() {
        RecordingAuthz authz = new RecordingAuthz();
        RequirementFlowService service = newFlowService(null, authz);

        try (var ignored = userContext()) {
            // require 过后即触达 null 依赖 NPE——捕获后只断言授权记录（见类注释）
            try {
                service.startPlan("p1", "r1", null);
            } catch (NullPointerException ignored2) {
            }
            try {
                service.importWiPlan("p2", "r2", "[]");
            } catch (NullPointerException ignored2) {
            }
        }
        assertEquals(List.of("session.create @p1", "work_item.create @p2"), authz.calls);
    }

    @Test
    void 产出推送按会话真实归属项目判定() {
        SessionEntity session = new SessionEntity();
        session.setProjectId("prv");
        SessionRepository sessionRepo = proxy(SessionRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(session);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RequirementFlowService service = newFlowService(sessionRepo, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class,
                    () -> service.publishOutput("s1", new PublishOutputRequest("a.md", "design", "r1", "create", null, null, null)));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode());
        }
    }

    @Test
    void verify人工触发与列表先判定() {
        VerifyService service = newVerifyService(null, new DenyingAuthz());

        try (var ignored = userContext()) {
            AuthorizationException e = assertThrows(AuthorizationException.class,
                    () -> service.triggerManual("prv", "r1", false, null));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode());
            assertThrows(AuthorizationException.class, () -> service.listRuns("prv", "r1"));
        }
    }

    @Test
    void verify实例详情按run真实归属项目在渲染前判定() {
        VerifyRunEntity run = new VerifyRunEntity();
        run.setProjectId("prv");
        VerifyRunRepository runRepo = proxy(VerifyRunRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.of(run);
            default -> throw new UnsupportedOperationException(m.getName());
        });
        RecordingAuthz authz = new RecordingAuthz();
        VerifyService denied = newVerifyService(runRepo, new DenyingAuthz());

        try (var ignored = userContext()) {
            assertThrows(AuthorizationException.class, () -> denied.getRun(7L));
        }
        // Recording 路径：require 记录后 toView 在 null 依赖上 NPE（日志装配），捕获后断言记录
        VerifyService recording = newVerifyService(runRepo, authz);
        try (var ignored = userContext()) {
            try {
                recording.getRun(7L);
            } catch (NullPointerException ignored2) {
            }
        }
        assertEquals(List.of("verify.read @prv"), authz.calls);
    }

    @Test
    void 无上下文不触发授权() {
        RequirementFlowService flow = newFlowService(null, new DenyingAuthz());
        VerifyService verify = newVerifyService(null, new DenyingAuthz());

        // 软边界：无上下文时 require 跳过，方法继续走到 null 依赖 NPE——断言抛的不是授权异常
        assertThrows(NullPointerException.class, () -> flow.startPlan("prv", "r1", null));
        assertThrows(NullPointerException.class, () -> verify.triggerManual("prv", "r1", false, null));
    }
}
