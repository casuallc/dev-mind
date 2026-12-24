package com.devmind.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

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
import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.repo.NotificationChannelRepository;
import com.devmind.notification.repo.NotificationPrefsRepository;
import com.devmind.notification.repo.NotificationRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/**
 * CAP-108 M2 通知域授权边界钉线：markRead/action 有执行上下文时先经引擎
 * require(notification.write, owner=recipient)，非接收人拒绝即 404 语义且不落库；
 * 广播（recipient==null）按当前用户自归属处理，保住「任何人可标己读广播」语义；
 * 无上下文跳过引擎，visibleToCurrent 兜底（fail-closed 不降级）。
 */
class NotificationAuthzBoundaryTest {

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

    private final NotificationRepository repo = mock(NotificationRepository.class);

    private NotificationService service(AuthorizationService authz) {
        return new NotificationService(repo, mock(NotificationChannelRepository.class),
                mock(NotificationPrefsRepository.class), null, new ObjectMapper(), List.of(), null, authz, null);
    }

    private void loginAs(String username) {
        ExecutionContextHolder.set(ExecutionContext
                .builder(SubjectType.USER, username, ExecutionSource.WEB)
                .subjectId(username).build());
    }

    @AfterEach
    void clearContext() {
        ExecutionContextHolder.clear();
    }

    private NotificationEntity entity(Long id, String recipient) {
        NotificationEntity e = new NotificationEntity();
        e.setId(id);
        e.setLevel(NotificationLevel.P2);
        e.setEventType("TEST");
        e.setTitle("t");
        e.setRecipient(recipient);
        return e;
    }

    @Test
    void 引擎拒绝即404且不落库() {
        loginAs("alice");
        when(repo.findById(9L)).thenReturn(Optional.of(entity(9L, "bob")));
        NotificationService svc = service(new DenyingAuthz());

        AuthorizationException e = assertThrows(AuthorizationException.class, () -> svc.markRead(9L));
        assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode(), "RESOURCE_HIDDEN 对外 404");
        assertThrows(AuthorizationException.class, () -> svc.action(9L, "view"));
        verify(repo, never()).save(any());
    }

    @Test
    void 定向本人经引擎放行且归属传参正确() {
        loginAs("alice");
        when(repo.findById(2L)).thenReturn(Optional.of(entity(2L, "alice")));
        RecordingAuthz authz = new RecordingAuthz();

        service(authz).markRead(2L);

        assertEquals(List.of("notification.write @alice"), authz.calls);
        verify(repo).save(any());
    }

    @Test
    void 广播按当前用户自归属_任何人可标己读() {
        loginAs("bob");
        when(repo.findById(1L)).thenReturn(Optional.of(entity(1L, null)));
        RecordingAuthz authz = new RecordingAuthz();

        service(authz).markRead(1L);

        assertEquals(List.of("notification.write @bob"), authz.calls,
                "广播归属=当前用户，OWNER_ONLY 恒放行");
        verify(repo).save(any());
    }

    @Test
    void 无上下文跳过引擎由可见性兜底() {
        RecordingAuthz authz = new RecordingAuthz();
        when(repo.findById(9L)).thenReturn(Optional.of(entity(9L, "bob")));
        when(repo.findById(1L)).thenReturn(Optional.of(entity(1L, null)));

        // 定向他人：无上下文 currentUser()=local ≠ bob → 404（fail-closed 不降级）
        DevMindException e = assertThrows(DevMindException.class, () -> service(authz).markRead(9L));
        assertEquals(ErrorCode.NOT_FOUND, e.getErrorCode());
        // 广播：无上下文仍可标己读（单租户口径不变）
        service(authz).markRead(1L);
        assertTrue(authz.calls.isEmpty(), "无上下文不得触发引擎判定");
    }
}
