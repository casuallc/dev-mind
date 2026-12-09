package com.devmind.knowledge.plugin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HtmlToMarkdown：标题/链接/列表/实体/脚本剔除与空行折叠的确定性转换。
 */
class HtmlToMarkdownTest {

    @Test
    void extractTitleDecodesEntities() {
        assertEquals("指南 & 实践", HtmlToMarkdown.extractTitle(
                "<html><head><title>指南 &amp; 实践</title></head></html>"));
        assertNull(HtmlToMarkdown.extractTitle("<html><body>无标题</body></html>"));
        assertNull(HtmlToMarkdown.extractTitle(null));
    }

    @Test
    void convertsHeadingsLinksAndLists() {
        String html = """
                <html><body>
                <h1>概述</h1>
                <p>第一段&nbsp;内容。</p>
                <ul><li>条目一</li><li>条目二</li></ul>
                <p>参考 <a href="https://wiki.corp/page">内部 Wiki</a>。</p>
                <h2 id="sec">二级标题</h2>
                </body></html>
                """;
        String md = HtmlToMarkdown.convert(html);
        assertTrue(md.contains("# 概述"));
        assertTrue(md.contains("## 二级标题"));
        assertTrue(md.contains("- 条目一"));
        assertTrue(md.contains("- 条目二"));
        assertTrue(md.contains("[内部 Wiki](https://wiki.corp/page)"));
        assertTrue(md.contains("第一段 内容。"));
    }

    @Test
    void stripsScriptsStylesAndComments() {
        String html = """
                <body><script>var x = 1;</script><style>.a{color:red}</style>
                <!-- 注释 --><p>正文</p></body>
                """;
        String md = HtmlToMarkdown.convert(html);
        assertTrue(md.contains("正文"));
        assertTrue(!md.contains("var x"));
        assertTrue(!md.contains("color"));
        assertTrue(!md.contains("注释"));
    }

    @Test
    void collapsesBlankLinesAndNumericEntities() {
        String html = "<p>一</p>\n\n\n\n<p>二 &#65; 三</p>";
        String md = HtmlToMarkdown.convert(html);
        assertEquals("一\n\n二 A 三", md);
    }

    @Test
    void anchorWithoutHrefKeepsText() {
        String md = HtmlToMarkdown.convert("<a name=\"x\">锚点</a>");
        assertEquals("锚点", md);
    }
}
