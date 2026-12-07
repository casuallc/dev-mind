package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** CAP-119 FR-03：文本解析产出可定位章节（标题行号 / 行块 / 全文）。 */
class TextParserTest {

    private final MarkdownParser markdown = new MarkdownParser();
    private final KnowledgeProperties props = new KnowledgeProperties();

    @Test
    void markdownHeadingsBecomeLineRefsCoveringTheirContent() {
        String text = "# 一级\n正文A\n## 二级\n正文B\n";
        KnowledgeParser.ParsedDocument doc = markdown.parse(text.getBytes(StandardCharsets.UTF_8), props);

        assertThat(doc.status()).isEqualTo("SUCCEEDED");
        assertThat(doc.sections()).hasSize(2);
        assertThat(doc.sections().get(0).ref()).isEqualTo("L1");
        assertThat(doc.sections().get(0).label()).isEqualTo("一级");
        assertThat(doc.sections().get(0).start()).isZero();
        assertThat(doc.sections().get(1).ref()).isEqualTo("L3");
        assertThat(doc.body().substring(doc.sections().get(1).start(), doc.sections().get(1).end()))
                .contains("正文B");
    }

    @Test
    void markdownWithoutHeadingsFallsBackToWholeDocumentRef() {
        KnowledgeParser.ParsedDocument doc = markdown.parse("纯文本\n无标题".getBytes(StandardCharsets.UTF_8), props);

        assertThat(doc.sections()).hasSize(1);
        assertThat(doc.sections().get(0).ref()).isEqualTo("L1");
        assertThat(doc.sections().get(0).kind()).isEqualTo("DOCUMENT");
    }

    @Test
    void plainTextIsChunkedByLineBlocks() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 250; i++) {
            sb.append("第").append(i).append("行\n");
        }
        KnowledgeParser.ParsedDocument doc = new PlainTextParser(markdown)
                .parse(sb.toString().getBytes(StandardCharsets.UTF_8), props);

        List<KnowledgeParser.Section> sections = doc.sections();
        assertThat(sections).hasSize(3);
        assertThat(sections.get(0).ref()).isEqualTo("L1");
        assertThat(sections.get(1).ref()).isEqualTo("L101");
        assertThat(sections.get(2).ref()).isEqualTo("L201");
    }

    @Test
    void invalidUtf8IsDecodedAsPartialInsteadOfFailing() {
        byte[] gbk = "中文内容".getBytes(java.nio.charset.Charset.forName("GB18030"));
        KnowledgeParser.ParsedDocument doc = markdown.parse(gbk, props);

        assertThat(doc.status()).isEqualTo("PARTIAL");
        assertThat(doc.error()).contains("GB18030");
        assertThat(doc.body()).contains("中文内容");
    }
}
