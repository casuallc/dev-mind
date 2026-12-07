package com.devmind.knowledge.config;

import com.devmind.common.crypto.SecretCipher;
import org.springframework.stereotype.Component;

/**
 * CAP-119 FR-07 来源凭据加密：独立域 {@value #DOMAIN}（发布后禁改），密钥链同 CAP-48 约定
 * （显式配置 devmind.knowledge.crypto-key → data/auth.key → 自动生成 data/knowledge-crypto.key）。
 */
@Component
public class KnowledgeCipher {

    /** 域分隔串一经发布不得更改，否则存量密文全部解不开。 */
    public static final String DOMAIN = "knowledge-source";

    private final SecretCipher cipher;

    public KnowledgeCipher(KnowledgeProperties props) {
        this.cipher = SecretCipher.create(props.getCryptoKey(), DOMAIN, "knowledge-crypto.key");
    }

    /** 空串原样返回。 */
    public String encrypt(String plaintext) {
        return cipher.encrypt(plaintext);
    }

    /** 非 enc1: 前缀视为明文原样返回；密文解密失败抛异常（宁可不可用）。 */
    public String decrypt(String value) {
        return cipher.decrypt(value);
    }

    public boolean isEncrypted(String value) {
        return cipher.isEncrypted(value);
    }
}
