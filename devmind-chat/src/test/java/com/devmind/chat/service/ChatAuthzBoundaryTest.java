package com.devmind.chat.service;

import com.devmind.auth.IdentityService;
import com.devmind.chat.config.ChatProperties;
import com.devmind.chat.model.ChatSessionEntity;
import com.devmind.chat.repo.ChatSessionRepository;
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
import com.devmind.common.notification.NotificationEvent;
import com.devmind.notification.NotificationPublisher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-108 M2 问答域授权边界钉线（无 Spring 上下文，JDK 动态代理假仓储）：
 * 有执行上下文时实例端点走引擎 require(chat.read/chat.write, owner=createdBy)，拒绝即 404 语义；
 * 无执行上下文（WS 线程无握手拦截，ExecutionContextHolder 为空）回退手工归属核对——fail-closed
 * 不可因接入引擎而降级：非本人照样 404、本人放行；历史无归属行放行且不触发引擎（空 owner 恒
 * RESOURCE_HIDDEN，会把老数据锁死）。
 */
class ChatAuthzBoundaryTest {

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    static class RecordingAuthz implements AuthorizationService {
        final List<String> calls = new ArrayList<>();

        @Override
        public void require(String operationId, ResourceTarget target) {
            calls.add(operationId + " @" + target.ownerId());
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
                    AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "归属他人不可见"), operationId);
        }

        @Override
        public AuthorizationDecision check(String operationId, ResourceTarget target) {
            return AuthorizationDecision.deny(ReasonCodes.RESOURCE_HIDDEN, "归属他人不可见");
        }
    }

    private final Map<String, ChatSessionEntity> store = new ConcurrentHashMap<>();

    private ChatSessionEntity putChat(String id, String owner) {
        ChatSessionEntity e = new ChatSessionEntity();
        e.setId(id);
        e.setCreatedBy(owner);
        e.setStatus("DONE"); // get 路径 liveState 需要合法状态名
        store.put(id, e);
        return e;
    }

    private ChatSessionRepository chatRepo() {
        return proxy(ChatSessionRepository.class, (p, m, args) -> switch (m.getName()) {
            case "findById" -> Optional.ofNullable(store.get((String) args[0]));
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> emptyProvider() {
        return proxy(ObjectProvider.class, (p, m, args) -> null);
    }

    /** 真实 IdentityService：无 SecurityContext 时 currentActor() 回退 LOCAL_USER（"local"）。 */
    private static IdentityService realIdentity() {
        return new IdentityService(null, null, null);
    }

    private ChatManagerService newService(AuthorizationService authz) {
        NotificationPublisher noop = (NotificationEvent e) -> { };
        return new ChatManagerService(realIdentity(), noop, chatRepo(), null, null,
                new ChatProperties(), JsonMapper.builder().build(),
                emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(), emptyProvider(), authz);
    }

    private static ExecutionContextHolder.Scope userContext(String username) {
        return ExecutionContextHolder.set(
                ExecutionContext.builder(SubjectType.USER, username, ExecutionSource.WEB).build());
    }

    @AfterEach
    void tearDown() {
        ExecutionContextHolder.clear();
    }

    @Test
    void 有上下文时get与input先经引擎判定_拒绝即404() {
        putChat("c1", "alice");
        ChatManagerService service = newService(new DenyingAuthz());

        try (var ignored = userContext("bob")) {
            AuthorizationException e = assertThrows(AuthorizationException.class, () -> service.get("c1"));
            assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
            assertThrows(AuthorizationException.class, () -> service.input("c1", "你好"));
        }
    }

    @Test
    void 有上下文时判定操作与归属传参正确() {
        putChat("c1", "alice");
        RecordingAuthz authz = new RecordingAuthz();
        ChatManagerService service = newService(authz);

        try (var ignored = userContext("alice")) {
            service.get("c1"); // 终态会话读视图：空依赖即可走通
            // input 过 require 后无运行中报 NOT_FOUND——捕获后只断言授权记录
            assertThrows(DevMindException.class, () -> service.input("c1", "你好"));
        }
        assertEquals(List.of("chat.read @alice", "chat.write @alice"), authz.calls);
    }

    @Test
    void 无上下文回退手工归属核对_非本人404且不触发引擎() {
        putChat("c1", "alice");
        RecordingAuthz authz = new RecordingAuthz();
        ChatManagerService service = newService(authz);

        // 无执行上下文（WS 线程形态）：引擎跳过，手工核对 actor="local" ≠ alice → 404
        DevMindException e = assertThrows(DevMindException.class, () -> service.get("c1"));
        assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode());
        assertTrue(authz.calls.isEmpty(), "无上下文不得触发引擎判定");
    }

    @Test
    void 无上下文回退手工核对_本人放行() {
        putChat("c1", IdentityService.LOCAL_USER);
        ChatManagerService service = newService(new DenyingAuthz());

        service.get("c1"); // 不抛即放行（createdBy == 回退 actor）
    }

    @Test
    void 历史无归属行放行且不触发引擎() {
        putChat("c1", null);
        putChat("c2", "  ");
        RecordingAuthz authz = new RecordingAuthz();
        ChatManagerService service = newService(authz);

        try (var ignored = userContext("alice")) {
            service.get("c1");
            service.get("c2");
        }
        assertTrue(authz.calls.isEmpty(), "无归属行不得触发引擎判定（空 owner 恒 RESOURCE_HIDDEN 会锁死老数据）");
    }
}
