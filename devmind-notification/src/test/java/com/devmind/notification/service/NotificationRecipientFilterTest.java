package com.devmind.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.exception.DevMindException;
import com.devmind.notification.dto.NotificationView;
import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.repo.NotificationChannelRepository;
import com.devmind.notification.repo.NotificationPrefsRepository;
import com.devmind.notification.repo.NotificationRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

/** CAP-62 FR-04：站内通知按接收人过滤——列表/未读/已读/动作均只见 广播+定向本人。 */
class NotificationRecipientFilterTest {

    private final NotificationRepository repo = mock(NotificationRepository.class);

    private NotificationService service() {
        return new NotificationService(repo, mock(NotificationChannelRepository.class),
                mock(NotificationPrefsRepository.class), null, new ObjectMapper(), List.of(), null, null, null);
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
    void listFiltersByCurrentUser() {
        loginAs("alice");
        when(repo.listVisible("alice")).thenReturn(List.of(entity(1L, null), entity(2L, "alice")));

        List<NotificationView> views = service().list(null, false, 0);

        assertEquals(2, views.size());
        verify(repo).listVisible("alice");
        verify(repo, never()).listVisible(eq("bob"));
    }

    @Test
    void listFallsBackToLocalUserWithoutContext() {
        when(repo.listVisible("local")).thenReturn(List.of());

        service().list(null, false, 0);

        verify(repo).listVisible("local");
    }

    @Test
    void unreadCountFiltersByCurrentUser() {
        loginAs("alice");
        when(repo.countUnreadVisible("alice")).thenReturn(3L);

        assertEquals(3L, service().unreadCount());
    }

    @Test
    void markReadOnOthersTargetedNotificationIsNotFound() {
        loginAs("alice");
        when(repo.findById(9L)).thenReturn(Optional.of(entity(9L, "bob")));

        DevMindException ex = assertThrows(DevMindException.class, () -> service().markRead(9L));

        assertTrue(ex.getMessage().contains("通知不存在"));
        verify(repo, never()).save(any());
    }

    @Test
    void markReadOnBroadcastOrOwnNotificationWorks() {
        loginAs("alice");
        when(repo.findById(1L)).thenReturn(Optional.of(entity(1L, null)));
        when(repo.findById(2L)).thenReturn(Optional.of(entity(2L, "alice")));

        service().markRead(1L);
        service().markRead(2L);

        ArgumentCaptor<NotificationEntity> captor = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(repo, org.mockito.Mockito.times(2)).save(captor.capture());
        assertTrue(captor.getAllValues().stream().allMatch(e -> e.getReadAt() != null));
    }

    @Test
    void actionOnOthersTargetedNotificationIsNotFound() {
        loginAs("alice");
        when(repo.findById(9L)).thenReturn(Optional.of(entity(9L, "bob")));

        assertThrows(DevMindException.class, () -> service().action(9L, "view"));
    }

    @Test
    void markAllReadOnlyTouchesVisibleUnread() {
        loginAs("alice");
        when(repo.listUnreadVisible("alice")).thenReturn(List.of(entity(1L, null), entity(2L, "alice")));

        int n = service().markAllRead();

        assertEquals(2, n);
        verify(repo).listUnreadVisible("alice");
    }

    @Test
    void emitPersistsRecipientAndDedupIsPerRecipient() {
        com.devmind.notification.config.NotificationProperties props =
                mock(com.devmind.notification.config.NotificationProperties.class);
        when(props.dedupMinutes()).thenReturn(30);
        NotificationService svc = new NotificationService(repo, mock(NotificationChannelRepository.class),
                mock(NotificationPrefsRepository.class), props, new ObjectMapper(), List.of(), null, null, null);
        when(repo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        svc.emit(new com.devmind.notification.dto.NotificationDraft(NotificationLevel.P1,
                "PROJECT_MEMBERSHIP_CHANGED", "t", "b", "PROJECT", "p1", "p1", List.of(), "alice"));

        ArgumentCaptor<NotificationEntity> captor = ArgumentCaptor.forClass(NotificationEntity.class);
        verify(repo, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
        assertEquals("alice", captor.getAllValues().get(0).getRecipient());
        // 去重键带接收人：同一实体对不同接收人各发一条
        verify(repo).countDuplicates(eq("PROJECT_MEMBERSHIP_CHANGED"), eq("p1"), any(), eq("alice"));
    }
}
