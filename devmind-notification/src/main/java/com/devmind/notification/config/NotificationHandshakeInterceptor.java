package com.devmind.notification.config;

import com.devmind.common.notification.AccessTokenVerifier;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * CAP-127 FR-06：通知 WS 握手鉴权。{@code /ws/**} 在 Security 链中 permitAll，
 * 必须在这里硬校验——凭据取 {@code ?access_token=}（优先）或 {@code Authorization: Bearer}，
 * 经 {@link AccessTokenVerifier} 验签得到用户名写入连接属性；缺失/非法/过期一律 401 拒绝握手（不升级 101）。
 */
@Component
public class NotificationHandshakeInterceptor implements HandshakeInterceptor {

    public static final String USERNAME_ATTRIBUTE = "username";

    private static final Logger log = LoggerFactory.getLogger(NotificationHandshakeInterceptor.class);

    private final ObjectProvider<AccessTokenVerifier> tokenVerifier;

    public NotificationHandshakeInterceptor(ObjectProvider<AccessTokenVerifier> tokenVerifier) {
        this.tokenVerifier = tokenVerifier;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String token = queryParam(request, "access_token");
        if (token == null || token.isBlank()) {
            String auth = request.getHeaders().getFirst("Authorization");
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                token = auth.substring(7).trim();
            }
        }
        AccessTokenVerifier verifier = tokenVerifier.getIfAvailable();
        Optional<String> username = verifier == null ? Optional.empty() : verifier.verify(token);
        if (username.isEmpty() || username.get().isBlank()) {
            log.debug("通知 WS 握手拒绝(未认证): uri={}", request.getURI());
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        attributes.put(USERNAME_ATTRIBUTE, username.get());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // no-op
    }

    private static String queryParam(ServerHttpRequest request, String name) {
        if (request instanceof ServletServerHttpRequest servlet) {
            HttpServletRequest req = servlet.getServletRequest();
            return req.getParameter(name);
        }
        String query = request.getURI().getQuery();
        if (query == null) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}
