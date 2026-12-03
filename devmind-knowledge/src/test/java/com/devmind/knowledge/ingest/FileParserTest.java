package com.devmind.knowledge.ingest;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FileParser 单元测试（CAP-117 FR-04）：编码回退、空解析/超限拒绝、Tika HTML 链路。 */
class FileParserTest {

    @TempDir
    Path dir;

    private final FileParser parser = new FileParser(new KnowledgeProperties());

    private Path write(String name, String content, Charset charset) throws Exception {
        Path p = dir.resolve(name);
        Files.writeString(p, content, charset);
        return p;
    }

    @Test
    void parsesUtf8MarkdownAsNativeText() throws Exception {
        Path p = write("guide.md", "# 标题\n\n正文内容\n", StandardCharsets.UTF_8);
        String result = parser.parse(p, "guide.md");
        assertEquals("# 标题\n\n正文内容", result);
    }

    @Test
    void fallsBackToGb18030ForLegacyChineseTxt() throws Exception {
        Path p = dir.resolve("legacy.txt");
        Files.write(p, "实施交付要点".getBytes(Charset.forName("GB18030")));
        String result = parser.parse(p, "legacy.txt");
        assertEquals("实施交付要点", result);
    }

    @Test
    void stripsBomAndNormalizesLineEndings() throws Exception {
        Path p = dir.resolve("bom.md");
        Files.write(p, ("﻿第一行\r\n第二行\r\n\r\n\r\n第三行").getBytes(StandardCharsets.UTF_8));
        String result = parser.parse(p, "bom.md");
        assertEquals("第一行\n第二行\n\n第三行", result);
    }

    @Test
    void blankDocumentRejectedAsParseEmpty() throws Exception {
        Path p = write("empty.md", "  \n  \n", StandardCharsets.UTF_8);
        FileParseException ex = assertThrows(FileParseException.class, () -> parser.parse(p, "empty.md"));
        assertEquals("PARSE_EMPTY", ex.getCode());
    }

    @Test
    void overLimitDocumentRejectedNotTruncated() throws Exception {
        KnowledgeProperties props = new KnowledgeProperties();
        props.getUpload().setMaxParsedChars(100);
        FileParser limited = new FileParser(props);
        Path p = write("big.md", "x".repeat(200), StandardCharsets.UTF_8);
        FileParseException ex = assertThrows(FileParseException.class, () -> limited.parse(p, "big.md"));
        assertEquals("PARSE_TOO_LARGE", ex.getCode());
        assertTrue(ex.getMessage().contains("拆分文档"));
    }

    @Test
    void htmlGoesThroughTikaAndBecomesMarkdown() throws Exception {
        String html = "<html><body><h1>部署指南</h1><p>第一步：检查环境。</p><ul><li>JDK 21</li><li>H2</li></ul></body></html>";
        Path p = write("page.html", html, StandardCharsets.UTF_8);
        String result = parser.parse(p, "page.html");
        assertTrue(result.contains("# 部署指南"), "应保留标题层级: " + result);
        assertTrue(result.contains("第一步：检查环境。"), "应保留段落: " + result);
        assertTrue(result.contains("- JDK 21"), "应保留列表: " + result);
    }

    @Test
    void unsupportedBinaryReportedNotEmptyDocument() throws Exception {
        // 全零字节伪装成 png：Tika 解析出空内容 → PARSE_EMPTY 显式失败而非静默入库
        Path p = dir.resolve("fake.png");
        Files.write(p, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 0, 0, 0, 0, 0});
        assertThrows(FileParseException.class, () -> parser.parse(p, "fake.png"));
    }

    @Test
    void detectMimeFallsBackGracefully() throws Exception {
        Path p = write("a.md", "hello", StandardCharsets.UTF_8);
        String mime = parser.detectMime(p, "a.md");
        assertFalse(mime.isBlank());
    }
}
