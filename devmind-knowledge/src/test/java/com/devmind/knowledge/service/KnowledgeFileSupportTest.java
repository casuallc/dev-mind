package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** CAP-119 FR-02：后缀白名单 + 实际内容校验（后缀不可信）。 */
class KnowledgeFileSupportTest {

    @Test
    void mapsSupportedExtensionsAndRejectsLegacyFormats() {
        assertThat(KnowledgeFileSupport.formatOfFile("指南.pdf")).isEqualTo("PDF");
        assertThat(KnowledgeFileSupport.formatOfFile("A.DOCX")).isEqualTo("DOCX");
        assertThatThrownBy(() -> KnowledgeFileSupport.formatOfFile("旧文.doc"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("另存为");
        assertThatThrownBy(() -> KnowledgeFileSupport.formatOfFile("a.exe"))
                .isInstanceOf(DevMindException.class);
        assertThatThrownBy(() -> KnowledgeFileSupport.formatOfFile("无后缀"))
                .isInstanceOf(DevMindException.class);
    }

    @Test
    void textSubmissionOnlyAcceptsMarkdownOrPlainText() {
        assertThat(KnowledgeFileSupport.formatOfText(null)).isEqualTo("TXT");
        assertThat(KnowledgeFileSupport.formatOfText("md")).isEqualTo("MD");
        assertThatThrownBy(() -> KnowledgeFileSupport.formatOfText("PDF"))
                .isInstanceOf(DevMindException.class);
    }

    @Test
    void rejectsContentThatDoesNotMatchDeclaredFormat() {
        assertThatThrownBy(() -> KnowledgeFileSupport.validateContent("PDF",
                "plain text".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("不是有效 PDF");
        assertThatThrownBy(() -> KnowledgeFileSupport.validateContent("TXT",
                new byte[]{'a', 0, 'b'}))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("二进制");
        assertThatThrownBy(() -> KnowledgeFileSupport.validateContent("TXT", new byte[0]))
                .isInstanceOf(DevMindException.class);
    }

    @Test
    void docxRequiresOoxmlStructureEntry() throws Exception {
        assertThatThrownBy(() -> KnowledgeFileSupport.validateContent("DOCX", zip("other.xml")))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("word/document.xml");
        KnowledgeFileSupport.validateContent("DOCX", zip("[Content_Types].xml", "word/document.xml"));
        KnowledgeFileSupport.validateContent("PPTX", zip("[Content_Types].xml", "ppt/presentation.xml"));
        KnowledgeFileSupport.validateContent("XLSX", zip("[Content_Types].xml", "xl/workbook.xml"));
    }

    @Test
    void acceptsValidPdfMagicHeader() {
        KnowledgeFileSupport.validateContent("PDF", "%PDF-1.7\n...".getBytes(StandardCharsets.ISO_8859_1));
    }

    private static byte[] zip(String... names) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write("<xml/>".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return out.toByteArray();
    }
}
