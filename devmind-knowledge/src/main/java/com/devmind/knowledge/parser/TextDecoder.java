package com.devmind.knowledge.parser;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** 文本解码：先严格 UTF-8，再 GB18030（Windows 中文样本），最后 UTF-8 替换并标记部分解析。 */
final class TextDecoder {

    private TextDecoder() {
    }

    record Decoded(String text, boolean partial) {
    }

    static Decoded decode(byte[] bytes) {
        Decoded utf8 = strict(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return new Decoded(stripBom(utf8.text), false);
        }
        Decoded gb = strict(bytes, Charset.forName("GB18030"));
        if (gb != null) {
            return new Decoded(stripBom(gb.text), true);
        }
        return new Decoded(stripBom(new String(bytes, StandardCharsets.UTF_8)), true);
    }

    private static Decoded strict(byte[] bytes, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = decoder.decode(ByteBuffer.wrap(bytes));
            return new Decoded(chars.toString(), false);
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String stripBom(String text) {
        return text.startsWith("﻿") ? text.substring(1) : text;
    }
}
