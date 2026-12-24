package com.devmind.notification.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.devmind.notification.config.NotificationHandshakeInterceptor;
import com.devmind.notification.dto.NotificationView;
import com.devmind.notification.model.NotificationEntity;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.repo.NotificationRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * CAP-127 FR-06：通知 WS 路由——快照只含连接用户未读可见（本人定向 + 历史广播），
 * 定向增量帧只发接收人匹配连接，广播帧发全部连接。
 */
class NotificationWsHandlerRoutingTest {

    private final NotificationRepository repo = mock(NotificationRepository.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final NotificationWsHandler handler = new NotificationWsHandler(repo, mapper);

    private static class FakeSession implements WebSocketSession {
        final Map<String, Object> attributes = new HashMap<>();
        final List<String> sent = new ArrayList<>();
        final String id;
        boolean open = true;

        FakeSession(String id, String username) {
            this.id = id;
            if (username != null) {
                attributes.put(NotificationHandshakeInterceptor.USERNAME_ATTRIBUTE, username);
            }
        }

        @Override public String getId() { return id; }
        @Override public Map<String, Object> getAttributes() { return attributes; }
        @Override public boolean isOpen() { return open; }
        @Override public void sendMessage(WebSocketMessage<?> message) {
            sent.add(((TextMessage) message).getPayload());
        }
        @Override public org.springframework.http.HttpHeaders getHandshakeHeaders() { return new org.springframework.http.HttpHeaders(); }
        @Override public java.security.Principal getPrincipal() { return null; }
        @Override public java.net.InetSocketAddress getLocalAddress() { return null; }
        @Override public java.net.InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return null; }
        @Override public java.net.URI getUri() { return java.net.URI.create("/ws/notifications/stream"); }
        @Override public void setTextMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getTextMessageSizeLimit() { return 0; }
        @Override public void setBinaryMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getBinaryMessageSizeLimit() { return 0; }
        @Override public java.util.List<org.springframework.web.socket.WebSocketExtension> getExtensions() { return List.of(); }
        @Override public void close(org.springframework.web.socket.CloseStatus status) { open = false; }
        @Override public void close() { open = false; }
    }

    private NotificationEntity entity(Long id, String recipient, String title) {
        NotificationEntity e = new NotificationEntity();
        e.setId(id);
        e.setLevel(NotificationLevel.P2);
        e.setEventType("TEST");
        e.setTitle(title);
        e.setRecipient(recipient);
        return e;
    }

    private NotificationView view(Long id, String recipient) {
        return new NotificationView(id, NotificationLevel.P2, "TEST", "t" + id, null, null, null,
                null, List.of(), Map.of(), null, null, recipient);
    }

    @Test
    void snapshotOnlyContainsConnectionUserVisibleUnread() {
        when(repo.listUnreadVisible("alice")).thenReturn(List.of(entity(1L, "alice", "a"), entity(2L, null, "b")));
        FakeSession alice = new FakeSession("s1", "alice");

        handler.afterConnectionEstablished(alice);

        assertEquals(1, alice.sent.size());
        JsonNode frame = mapper.readTree(alice.sent.get(0));
        assertEquals("snapshot", frame.path("type").asText());
        assertEquals(2, frame.path("notifications").size());
        assertEquals("alice", frame.path("notifications").get(0).path("recipient").asText());
        assertEquals("b", frame.path("notifications").get(1).path("title").asText());
    }

    @Test
    void targetedNotificationGoesOnlyToMatchingConnection() {
        FakeSession alice = new FakeSession("s1", "alice");
        FakeSession bob = new FakeSession("s2", "bob");
        handler.afterConnectionEstablished(alice);
        handler.afterConnectionEstablished(bob);
        alice.sent.clear();
        bob.sent.clear();

        handler.broadcast(view(10L, "alice"));

        assertEquals(1, alice.sent.size());
        assertTrue(alice.sent.get(0).contains("\"recipient\":\"alice\""));
        assertTrue(bob.sent.isEmpty());
    }

    @Test
    void broadcastRowGoesToAllConnections() {
        FakeSession alice = new FakeSession("s1", "alice");
        FakeSession bob = new FakeSession("s2", "bob");
        handler.afterConnectionEstablished(alice);
        handler.afterConnectionEstablished(bob);
        alice.sent.clear();
        bob.sent.clear();

        handler.broadcast(view(11L, null));

        assertEquals(1, alice.sent.size());
        assertEquals(1, bob.sent.size());
    }

    @Test
    void snapshotEmptyWhenConnectionHasNoUsername() {
        FakeSession anon = new FakeSession("s3", null);

        handler.afterConnectionEstablished(anon);

        JsonNode frame = mapper.readTree(anon.sent.get(0));
        assertEquals(0, frame.path("notifications").size());
        org.mockito.Mockito.verify(repo, org.mockito.Mockito.never()).listUnreadVisible(any());
    }
}
