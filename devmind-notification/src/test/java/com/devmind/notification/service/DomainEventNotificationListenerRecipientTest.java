package com.devmind.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.devmind.common.event.SimpleDomainEvent;
import com.devmind.common.event.TargetedNotificationEvent;
import com.devmind.notification.dto.NotificationDraft;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * CAP-127 FR-03：领域事件接收人口径——个人域定向真实 actor；项目域留空按成员扇出；平台域留空发管理员。
 */
class DomainEventNotificationListenerRecipientTest {

    private final NotificationService service = mock(NotificationService.class);
    private final DomainEventNotificationListener listener = new DomainEventNotificationListener(service);

    private NotificationDraft capture(SimpleDomainEvent event) {
        listener.on(event);
        ArgumentCaptor<NotificationDraft> captor = ArgumentCaptor.forClass(NotificationDraft.class);
        verify(service).emit(captor.capture());
        return captor.getValue();
    }

    @Test
    void personalDomainTargetsRealActor() {
        NotificationDraft d = capture(SimpleDomainEvent.of(
                "session.completed", "p1", null, "alice", "会话完成", "SESSION", "s1", true));

        assertEquals("alice", d.recipient());
        assertEquals("p1", d.projectId());
    }

    @Test
    void worklogAndGitrepoDomainsArePersonal() {
        listener.on(SimpleDomainEvent.of(
                "worklog.submitted", "p1", null, "alice", "工时", "WORKLOG", "w1", true));
        listener.on(SimpleDomainEvent.of(
                "gitrepo.clone-requested", "p1", null, "alice", "仓库", "GIT_REPO", "r1", null));

        ArgumentCaptor<NotificationDraft> captor = ArgumentCaptor.forClass(NotificationDraft.class);
        verify(service, times(2)).emit(captor.capture());
        assertEquals(List.of("alice", "alice"),
                captor.getAllValues().stream().map(NotificationDraft::recipient).toList());
    }

    @Test
    void personalDomainWithSystemActorFallsBackToProjectFanout() {
        NotificationDraft d = capture(SimpleDomainEvent.of(
                "session.completed", "p1", null, "system", "会话完成", "SESSION", "s1", true));

        assertNull(d.recipient());
        assertEquals("p1", d.projectId());
    }

    @Test
    void projectDomainLeavesRecipientEmptyForMemberFanout() {
        NotificationDraft d = capture(SimpleDomainEvent.of(
                "build.completed", "p1", null, "alice", "构建完成", "BUILD", "b1", true));

        assertNull(d.recipient());
        assertEquals("p1", d.projectId());
    }

    @Test
    void platformDomainWithoutProjectLeavesRecipientEmptyForAdmins() {
        NotificationDraft d = capture(SimpleDomainEvent.of(
                "backup.failed", null, null, "system", "备份失败", "BACKUP", "1", false));

        assertNull(d.recipient());
        assertNull(d.projectId());
    }

    @Test
    void targetedEventPassesExplicitRecipient() {
        TargetedNotificationEvent t = new TargetedNotificationEvent() {
            @Override public String type() { return "project.membership.changed"; }
            @Override public String recipient() { return "bob"; }
            @Override public String title() { return "成员变更"; }
            @Override public String body() { return "你已被加入项目"; }
            @Override public String entityType() { return "PROJECT"; }
            @Override public String entityId() { return "p1"; }
            @Override public String projectId() { return "p1"; }
            @Override public java.time.Instant occurredAt() { return java.time.Instant.now(); }
        };

        listener.on(t);

        ArgumentCaptor<NotificationDraft> captor = ArgumentCaptor.forClass(NotificationDraft.class);
        verify(service, times(1)).emit(captor.capture());
        assertEquals("bob", captor.getValue().recipient());
        assertEquals("PROJECT_MEMBERSHIP_CHANGED", captor.getValue().eventType());
    }
}
