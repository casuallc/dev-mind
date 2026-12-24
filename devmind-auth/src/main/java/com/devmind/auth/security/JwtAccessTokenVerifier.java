package com.devmind.auth.security;

import com.devmind.auth.JwtCodec;
import com.devmind.common.notification.AccessTokenVerifier;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * CAP-127 通知 WebSocket 握手鉴权实现：复用 CAP-01 JWT 校验（HS256 + 过期检查）。
 */
@Component
public class JwtAccessTokenVerifier implements AccessTokenVerifier {

    private final JwtCodec jwtCodec;

    public JwtAccessTokenVerifier(JwtCodec jwtCodec) {
        this.jwtCodec = jwtCodec;
    }

    @Override
    public Optional<String> verify(String token) {
        return jwtCodec.verify(token).map(JwtCodec.JwtClaims::subject);
    }
}
