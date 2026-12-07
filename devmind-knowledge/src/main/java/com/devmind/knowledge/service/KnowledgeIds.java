package com.devmind.knowledge.service;

import java.security.SecureRandom;
import java.util.HexFormat;

/** CAP-119 id 生成：前缀 + 8 字节安全随机 hex（与平台 TaskIds 同口径，便于人工辨认资源类型）。 */
public final class KnowledgeIds {

    private static final SecureRandom RANDOM = new SecureRandom();

    private KnowledgeIds() {
    }

    public static String of(String prefix) {
        byte[] raw = new byte[8];
        RANDOM.nextBytes(raw);
        return prefix + "_" + HexFormat.of().formatHex(raw);
    }
}
