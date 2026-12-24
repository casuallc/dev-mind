package com.devmind.common.notification;

import java.util.Optional;

/**
 * CAP-127 访问令牌校验 SPI：WS 握手等非 HTTP 认证链场景用。
 *
 * <p>由 devmind-auth 实现（委托 JWT 验签：签名/格式/过期任一不过返回 empty），
 * 通知模块经 {@code ObjectProvider} 探测：缺席时握手一律拒绝（fail-closed）。</p>
 */
public interface AccessTokenVerifier {

    /**
     * 校验访问令牌并返回所属用户名。
     *
     * @param token 访问令牌（JWT）
     * @return 校验通过返回用户名；缺失/非法/过期返回 empty
     */
    Optional<String> verify(String token);
}
