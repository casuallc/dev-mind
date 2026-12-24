package com.devmind.notification.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.devmind.common.authz.ExecutionContext;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ExecutionSource;
import com.devmind.common.authz.SubjectType;
import com.devmind.common.notification.NotificationAudienceProvider;
import com.devmind.notification.channel.NotificationChannel;
import com.devmind.notification.config.NotificationProperties;
import com.devmind.notification.dto.NotificationDraft;
import com.devmind.notification.dto.NotificationView;
import com.devmind.notification.model.NotificationChannelEntity;
import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.model.NotificationPrefsEntity;
import com.devmind.notification.repo.NotificationChannelRepository;
import com.devmind.notification.repo.NotificationPrefsRepository;
import com.devmind.notification.repo.NotificationRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.ObjectMapper;

/**
 * CAP-127：接收人解析扇出、逐人去重、外部通道按次发送与按人门槛状态。
 */
class NotificationAudienceFanoutTest {

    private final NotificationRepository repo = mock(NotificationRepository.class);
    private final NotificationChannelRepository channelRepo = mock(NotificationChannelRepository.class);
    private final NotificationPrefsRepository prefsRepo = mock(NotificationPrefsRepository.class);
    private final List<NotificationEntity> saved = new ArrayList<>();
    private final Map<String, NotificationPrefsEntity> prefs = new HashMap<>();

    private NotificationService service(NotificationAudienceProvider provider, List<NotificationChannel> channels) {
        when(repo.save(any())).thenAnswer(inv -> {
            NotificationEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId((long) (saved.size() + 1));
                saved.add(e);
            }
            return e;
        });
        when(channelRepo.findAll()).thenReturn(List.of());
        when(prefsRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(prefs.get(inv.getArgument(0))));
        when(prefsRepo.save(any())).thenAnswer(inv -> {
            NotificationPrefsEntity p = inv.getArgument(0);
            prefs.put(p.getUserId(), p);
            return p;
        });
        ObjectProvider<NotificationAudienceProvider> providerHolder = mock(ObjectProvider.class);
        when(providerHolder.getIfAvailable()).thenReturn(provider);
        NotificationProperties props = new NotificationProperties(5);
        return new NotificationService(repo, channelRepo, prefsRepo, props, new ObjectMapper(),
                channels, null, null, providerHolder);
    }

    private NotificationAudienceProvider audience(List<String> members, List<String> admins) {
        NotificationAudienceProvider p = mock(NotificationAudienceProvider.class);
        when(p.projectMembers(any())).thenReturn(members);
        when(p.admins()).thenReturn(admins);
        return p;
    }

    private NotificationDraft draft(String recipient, String projectId, NotificationLevel level, String eventType) {
        return new NotificationDraft(level, eventType, "标题", "正文", "PROJECT", "e1",
                projectId, List.of(), recipient);
    }

    @AfterEach
    void clear() {
        ExecutionContextHolder.clear();
    }

    @Test
    void explicitRecipientProducesSingleRow() {
        NotificationAudienceProvider provider = audience(List.of("alice", "bob"), List.of("admin"));

        service(provider, List.of()).emit(draft("carol", "p1", NotificationLevel.P1, "DIRECT"));

        assertEquals(1, saved.size());
        assertEquals("carol", saved.get(0).getRecipient());
        verify(provider, never()).projectMembers(any());
    }

    @Test
    void projectEventFansOutToMembers() {
        NotificationAudienceProvider provider = audience(List.of("alice", "bob"), List.of("admin"));

        NotificationView view = service(provider, List.of())
                .emit(draft(null, "p1", NotificationLevel.P0, "deploy"));

        assertEquals(List.of("alice", "bob"), saved.stream().map(NotificationEntity::getRecipient).toList());
        assertTrue(saved.stream().allMatch(e -> "p1".equals(e.getProjectId())));
        // 无登录上下文回退 local，不在接收人里 → 返回首行
        assertEquals("alice", view.recipient());
        verify(provider).projectMembers("p1");
        verify(provider, never()).admins();
    }

    @Test
    void projectWithNoMembersFallsBackToAdmins() {
        NotificationAudienceProvider provider = audience(List.of(), List.of("admin", "ops"));

        service(provider, List.of()).emit(draft(null, "p1", NotificationLevel.P1, "build"));

        assertEquals(List.of("admin", "ops"), saved.stream().map(NotificationEntity::getRecipient).toList());
        verify(provider).admins();
    }

    @Test
    void emptyAudienceFallsBackToBroadcastRow() {
        NotificationAudienceProvider provider = audience(List.of(), List.of());

        service(provider, List.of()).emit(draft(null, null, NotificationLevel.P2, "PLATFORM"));

        assertEquals(1, saved.size());
        assertNull(saved.get(0).getRecipient());
    }

    @Test
    void platformEventFansOutToAdmins() {
        NotificationAudienceProvider provider = audience(List.of("alice"), List.of("admin"));

        service(provider, List.of()).emit(draft(null, null, NotificationLevel.P1, "backup"));

        assertEquals(List.of("admin"), saved.stream().map(NotificationEntity::getRecipient).toList());
        verify(provider, never()).projectMembers(any());
    }

    @Test
    void withoutProviderFallsBackToBroadcastRow() {
        service(null, List.of()).emit(draft(null, "p1", NotificationLevel.P2, "build"));

        assertEquals(1, saved.size());
        assertNull(saved.get(0).getRecipient());
    }

    @Test
    void dedupIsPerRecipient() {
        NotificationAudienceProvider provider = audience(List.of("alice", "bob"), List.of());
        NotificationService svc = service(provider, List.of());
        when(repo.countDuplicates(eq("build"), eq("e1"), any(), eq("alice"))).thenReturn(1L);
        when(repo.countDuplicates(eq("build"), eq("e1"), any(), eq("bob"))).thenReturn(0L);

        svc.emit(draft(null, "p1", NotificationLevel.P1, "build"));

        assertEquals(1, saved.size());
        assertEquals("bob", saved.get(0).getRecipient());
    }

    @Test
    void externalChannelSentOnceAndPerRecipientGateStatusRecorded() {
        NotificationAudienceProvider provider = audience(List.of("alice", "bob"), List.of());
        NotificationChannel log = mock(NotificationChannel.class);
        when(log.code()).thenReturn("log");
        NotificationChannelEntity logCh = channel("log", true, "P2");

        NotificationPrefsEntity alicePrefs = new NotificationPrefsEntity();
        alicePrefs.setUserId("alice");
        alicePrefs.setMutesJson("{\"eventTypes\":[\"build\"]}");
        prefs.put("alice", alicePrefs);

        NotificationService svc = service(provider, List.of(log));
        when(channelRepo.findAll()).thenReturn(List.of(logCh));
        svc.emit(draft(null, "p1", NotificationLevel.P1, "build"));

        // 一次逻辑事件只外发一次（用通过门槛的 bob 的视图）
        ArgumentCaptor<NotificationView> sent = ArgumentCaptor.forClass(NotificationView.class);
        verify(log, times(1)).send(eq(logCh), sent.capture());
        assertEquals("bob", sent.getValue().recipient());
        NotificationEntity aliceRow = saved.stream().filter(e -> "alice".equals(e.getRecipient())).findFirst().orElseThrow();
        NotificationEntity bobRow = saved.stream().filter(e -> "bob".equals(e.getRecipient())).findFirst().orElseThrow();
        assertTrue(aliceRow.getChannelStatus().contains("SKIPPED:muted"), aliceRow.getChannelStatus());
        assertTrue(bobRow.getChannelStatus().contains("SENT"), bobRow.getChannelStatus());
    }

    @Test
    void externalChannelBlockedForAllKeepsEachRowGateStatus() {
        NotificationAudienceProvider provider = audience(List.of("alice", "bob"), List.of());
        NotificationChannel bark = mock(NotificationChannel.class);
        when(bark.code()).thenReturn("bark");
        NotificationChannelEntity barkCh = channel("bark", true, "P2");

        NotificationPrefsEntity alicePrefs = new NotificationPrefsEntity();
        alicePrefs.setUserId("alice");
        alicePrefs.setMutesJson("{\"eventTypes\":[\"build\"]}");
        prefs.put("alice", alicePrefs);
        NotificationPrefsEntity bobPrefs = new NotificationPrefsEntity();
        bobPrefs.setUserId("bob");
        bobPrefs.setQuietStart("00:00");
        bobPrefs.setQuietEnd("23:59");
        prefs.put("bob", bobPrefs);

        NotificationService svc = service(provider, List.of(bark));
        when(channelRepo.findAll()).thenReturn(List.of(barkCh));
        svc.emit(draft(null, "p1", NotificationLevel.P1, "build"));

        verify(bark, never()).send(any(), any());
        NotificationEntity aliceRow = saved.stream().filter(e -> "alice".equals(e.getRecipient())).findFirst().orElseThrow();
        NotificationEntity bobRow = saved.stream().filter(e -> "bob".equals(e.getRecipient())).findFirst().orElseThrow();
        assertTrue(aliceRow.getChannelStatus().contains("SKIPPED:muted"), aliceRow.getChannelStatus());
        assertTrue(bobRow.getChannelStatus().contains("SKIPPED:quiet-hours"), bobRow.getChannelStatus());
    }

    @Test
    void prefsAreIsolatedPerUser() {
        NotificationAudienceProvider provider = audience(List.of(), List.of());
        NotificationService svc = service(provider, List.of());

        loginAs("alice");
        svc.updatePrefs(new com.devmind.notification.dto.PrefsRequest(
                Map.of("eventTypes", List.of("BUILD")), "22:00", "07:00", List.of()));
        assertEquals("22:00", svc.getPrefs().quietStart());
        assertEquals(List.of("BUILD"), svc.getPrefs().mutes().get("eventTypes"));

        loginAs("bob");
        assertEquals(null, svc.getPrefs().quietStart());
        assertEquals(List.of(), svc.getPrefs().mutes().get("eventTypes"));
        svc.updatePrefs(new com.devmind.notification.dto.PrefsRequest(
                Map.of("eventTypes", List.of("DEPLOY")), null, null, List.of()));
        assertEquals(List.of("DEPLOY"), svc.getPrefs().mutes().get("eventTypes"));

        // alice 的偏好未被 bob 覆盖；行按真实用户名落库，绝不读写 local
        loginAs("alice");
        assertEquals("22:00", svc.getPrefs().quietStart());
        assertEquals(List.of("BUILD"), svc.getPrefs().mutes().get("eventTypes"));
        verify(prefsRepo, never()).findById(eq("local"));
        assertEquals(java.util.Set.of("alice", "bob"), prefs.keySet());
    }

    private void loginAs(String username) {
        ExecutionContextHolder.set(ExecutionContext
                .builder(SubjectType.USER, username, ExecutionSource.WEB)
                .subjectId(username).build());
    }

    private static NotificationChannelEntity channel(String code, boolean enabled, String threshold) {
        NotificationChannelEntity e = new NotificationChannelEntity();
        e.setCode(code);
        e.setEnabled(enabled);
        e.setLevelThreshold(threshold);
        e.setConfigJson("{}");
        return e;
    }
}
