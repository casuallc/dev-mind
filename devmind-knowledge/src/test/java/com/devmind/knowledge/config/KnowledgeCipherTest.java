package com.devmind.knowledge.config;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-07 来源凭据加密：显式密钥下加解密闭环；明文兼容；密文带 enc1: 前缀。 */
class KnowledgeCipherTest {

    private KnowledgeCipher cipher() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        KnowledgeProperties props = new KnowledgeProperties();
        props.setCryptoKey(Base64.getEncoder().encodeToString(key));
        return new KnowledgeCipher(props);
    }

    @Test
    void encryptDecryptRoundtrip() {
        KnowledgeCipher cipher = cipher();
        String secret = "token-abc-123";
        String encrypted = cipher.encrypt(secret);
        assertTrue(cipher.isEncrypted(encrypted));
        assertFalse(encrypted.contains(secret));
        assertEquals(secret, cipher.decrypt(encrypted));
    }

    @Test
    void plaintextAndEmptyPassThrough() {
        KnowledgeCipher cipher = cipher();
        assertEquals("plain", cipher.decrypt("plain"));
        assertEquals("", cipher.encrypt(""));
        assertFalse(cipher.isEncrypted("plain"));
    }
}
