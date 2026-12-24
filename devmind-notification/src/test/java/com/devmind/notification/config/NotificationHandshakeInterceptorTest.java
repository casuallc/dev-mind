package com.devmind.notification.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.devmind.common.notification.AccessTokenVerifier;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

/**
 * CAP-127 FR-06：通知 WS 握手鉴权——无/坏 token 401 拒绝；query access_token 与 Authorization Bearer 均通过并写入用户名。
 */
class NotificationHandshakeInterceptorTest {

    @SuppressWarnings("unchecked")
    private NotificationHandshakeInterceptor interceptor(AccessTokenVerifier verifier) {
        ObjectProvider<AccessTokenVerifier> holder = mock(ObjectProvider.class);
        when(holder.getIfAvailable()).thenReturn(verifier);
        return new NotificationHandshakeInterceptor(holder);
    }

    private AccessTokenVerifier verifier() {
        AccessTokenVerifier v = mock(AccessTokenVerifier.class);
        when(v.verify("good-token")).thenReturn(Optional.of("alice"));
        when(v.verify("bad-token")).thenReturn(Optional.empty());
        when(v.verify(null)).thenReturn(Optional.empty());
        return v;
    }

    private boolean handshake(NotificationHandshakeInterceptor i, MockHttpServletRequest req,
                              MockHttpServletResponse resp, Map<String, Object> attrs) {
        return i.beforeHandshake(new ServletServerHttpRequest(req), new ServletServerHttpResponse(resp),
                mock(WebSocketHandler.class), attrs);
    }

    @Test
    void rejectsMissingTokenWith401() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean ok = handshake(interceptor(verifier()), req, resp, attrs);

        assertFalse(ok);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), resp.getStatus());
        assertTrue(attrs.isEmpty());
    }

    @Test
    void rejectsInvalidTokenWith401() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        req.setParameter("access_token", "bad-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean ok = handshake(interceptor(verifier()), req, resp, attrs);

        assertFalse(ok);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), resp.getStatus());
        assertTrue(attrs.isEmpty());
    }

    @Test
    void rejectsWhenVerifierSpiAbsent() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        req.setParameter("access_token", "good-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();

        boolean ok = handshake(interceptor(null), req, resp, new HashMap<>());

        assertFalse(ok);
        assertEquals(HttpStatus.UNAUTHORIZED.value(), resp.getStatus());
    }

    @Test
    void acceptsQueryAccessTokenAndBindsUsername() {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        req.setParameter("access_token", "good-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean ok = handshake(interceptor(verifier()), req, resp, attrs);

        assertTrue(ok);
        assertEquals("alice", attrs.get(NotificationHandshakeInterceptor.USERNAME_ATTRIBUTE));
    }

    @Test
    void acceptsBearerHeader() {
        AccessTokenVerifier v = verifier();
        // 纯路径构造（非 Servlet request 场景也走 URI 解析）——这里仍用 servlet request 但只带 header
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        req.addHeader("Authorization", "Bearer good-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean ok = handshake(interceptor(v), req, resp, attrs);

        assertTrue(ok);
        assertEquals("alice", attrs.get(NotificationHandshakeInterceptor.USERNAME_ATTRIBUTE));
    }

    @Test
    void queryTokenTakesPrecedenceOverHeader() {
        AccessTokenVerifier v = mock(AccessTokenVerifier.class);
        when(v.verify("good-token")).thenReturn(Optional.of("bob"));
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/ws/notifications/stream");
        req.setParameter("access_token", "good-token");
        req.addHeader("Authorization", "Bearer bad-token");
        MockHttpServletResponse resp = new MockHttpServletResponse();
        Map<String, Object> attrs = new HashMap<>();

        boolean ok = handshake(interceptor(v), req, resp, attrs);

        assertTrue(ok);
        assertEquals("bob", attrs.get(NotificationHandshakeInterceptor.USERNAME_ATTRIBUTE));
    }
}
