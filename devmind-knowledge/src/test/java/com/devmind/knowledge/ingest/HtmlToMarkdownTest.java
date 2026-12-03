package com.devmind.knowledge.ingest;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HtmlToMarkdown 单元测试（CAP-117 FR-04）：标题/列表/表格/代码块/行内标记保真。 */
class HtmlToMarkdownTest {

    @Test
    void headingsKeepLevels() {
        String md = HtmlToMarkdown.convert("<h1>一级</h1><h3>三级</h3>");
        assertTrue(md.contains("# 一级"));
        assertTrue(md.contains("### 三级"));
    }

    @Test
    void orderedAndUnorderedLists() {
        String md = HtmlToMarkdown.convert("<ul><li>甲</li><li>乙</li></ul><ol><li>第一</li></ol>");
        assertTrue(md.contains("- 甲"));
        assertTrue(md.contains("- 乙"));
        assertTrue(md.contains("1. 第一"));
    }

    @Test
    void tableBecomesMarkdownTableWithEscapedPipes() {
        String md = HtmlToMarkdown.convert(
                "<table><tr><th>列A</th><th>列B</th></tr><tr><td>a|b</td><td>2</td></tr></table>");
        assertTrue(md.contains("| 列A | 列B |"));
        assertTrue(md.contains("| --- | --- |"));
        assertTrue(md.contains("a\\|b"));
    }

    @Test
    void preKeepsCodeBlock() {
        String md = HtmlToMarkdown.convert("<pre class=\"language-java\">int a = 1;\nint b = 2;\n</pre>");
        assertTrue(md.contains("```java\nint a = 1;\nint b = 2;\n```"));
    }

    @Test
    void inlineEmphasisAndLinksAndImages() {
        String md = HtmlToMarkdown.convert(
                "<p>这是<strong>重点</strong>和<em>斜体</em>、<code>code</code>、"
                        + "<a href=\"https://example.com\">链接</a>、"
                        + "<img src=\"p.png\" alt=\"图\">。</p>");
        assertTrue(md.contains("**重点**"));
        assertTrue(md.contains("*斜体*"));
        assertTrue(md.contains("`code`"));
        assertTrue(md.contains("[链接](https://example.com)"));
        assertTrue(md.contains("![图](p.png)"));
    }

    @Test
    void scriptAndStyleRemoved() {
        String md = HtmlToMarkdown.convert("<script>alert(1)</script><style>.a{}</style><p>正文</p>");
        assertEquals("正文", md);
    }

    @Test
    void blockquoteAndRule() {
        String md = HtmlToMarkdown.convert("<blockquote><p>引用内容</p></blockquote><hr><p>后续</p>");
        assertTrue(md.contains("> 引用内容"));
        assertTrue(md.contains("---"));
    }

    @Test
    void blankInputReturnsEmpty() {
        assertEquals("", HtmlToMarkdown.convert(null));
        assertEquals("", HtmlToMarkdown.convert("  "));
    }

    @Test
    void nestedListIndented() {
        String md = HtmlToMarkdown.convert("<ul><li>外层<ul><li>内层</li></ul></li></ul>");
        assertTrue(md.contains("- 外层"));
        assertTrue(md.contains("  - 内层"));
    }
}
