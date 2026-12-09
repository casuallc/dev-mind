package com.devmind.knowledge.plugin;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CAP-119 FR-20 链接采集：确定性最小 HTML→Markdown 转换（无外部依赖）。
 * 覆盖文档类页面常见结构（标题/列表/链接/段落）；复杂页面至少保留可读纯文本与链接。
 */
public final class HtmlToMarkdown {

    private HtmlToMarkdown() {
    }

    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SCRIPT = Pattern.compile("<script[^>]*>.*?</script>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern STYLE = Pattern.compile("<style[^>]*>.*?</style>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern COMMENT = Pattern.compile("<!--.*?-->", Pattern.DOTALL);
    private static final Pattern HEADING = Pattern.compile("<h([1-6])[^>]*>(.*?)</h\\1>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern ANCHOR = Pattern.compile("<a\\s[^>]*>(.*?)</a>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern HREF = Pattern.compile(
            "href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')", Pattern.CASE_INSENSITIVE);
    private static final Pattern LI_OPEN = Pattern.compile("<li[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern BR = Pattern.compile("<br\\s*/?>", Pattern.CASE_INSENSITIVE);
    private static final Pattern BLOCK_END = Pattern.compile(
            "</(p|div|li|tr|table|ul|ol|section|article|header|footer|blockquote|pre|h[1-6])\\s*>",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG = Pattern.compile("<[^>]+>");
    private static final Pattern NUMERIC = Pattern.compile("&#(\\d{1,7});");

    /** 提取 &lt;title&gt; 文本（实体解码）；无标题返回 null。 */
    public static String extractTitle(String html) {
        if (html == null) {
            return null;
        }
        Matcher m = TITLE.matcher(html);
        if (!m.find()) {
            return null;
        }
        String text = decodeEntities(stripTags(m.group(1))).trim();
        return text.isEmpty() ? null : text;
    }

    /** HTML → Markdown。 */
    public static String convert(String html) {
        String work = html == null ? "" : html;
        work = SCRIPT.matcher(work).replaceAll(" ");
        work = STYLE.matcher(work).replaceAll(" ");
        work = COMMENT.matcher(work).replaceAll(" ");

        StringBuffer sb = new StringBuffer(work.length());
        Matcher hm = HEADING.matcher(work);
        while (hm.find()) {
            int level = Integer.parseInt(hm.group(1));
            String text = decodeEntities(stripTags(hm.group(2))).trim();
            hm.appendReplacement(sb, Matcher.quoteReplacement(
                    "\n\n" + "#".repeat(level) + " " + text + "\n\n"));
        }
        hm.appendTail(sb);
        work = sb.toString();

        sb = new StringBuffer(work.length());
        Matcher am = ANCHOR.matcher(work);
        while (am.find()) {
            String text = decodeEntities(stripTags(am.group(1))).trim();
            String href = hrefOf(am.group(0));
            String replacement = href.isEmpty() ? text
                    : text.isEmpty() ? href : "[" + text + "](" + href + ")";
            am.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        am.appendTail(sb);
        work = sb.toString();

        work = LI_OPEN.matcher(work).replaceAll("\n- ");
        work = BLOCK_END.matcher(work).replaceAll("\n\n");
        work = BR.matcher(work).replaceAll("\n");
        work = decodeEntities(stripTags(work));
        return normalize(work);
    }

    private static String stripTags(String html) {
        return TAG.matcher(html).replaceAll("");
    }

    private static String hrefOf(String anchor) {
        Matcher m = HREF.matcher(anchor);
        if (!m.find()) {
            return "";
        }
        String v = m.group(1) != null ? m.group(1) : m.group(2);
        return v == null ? "" : v.trim();
    }

    /** 常见实体解码；&amp;amp; 最后处理避免二次解码。 */
    public static String decodeEntities(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuffer sb = new StringBuffer(text.length());
        Matcher nm = NUMERIC.matcher(text);
        while (nm.find()) {
            String repl;
            try {
                repl = String.valueOf((char) Integer.parseInt(nm.group(1)));
            } catch (NumberFormatException e) {
                repl = nm.group(0);
            }
            nm.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        nm.appendTail(sb);
        String s = sb.toString();
        s = s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&nbsp;", " ");
        return s.replace("&amp;", "&");
    }

    /** 行尾空白清理、空行折叠（至多一个空行）、首尾规整。 */
    private static String normalize(String text) {
        String[] lines = text.split("\n", -1);
        StringBuilder out = new StringBuilder(text.length());
        int blank = 0;
        boolean started = false;
        for (String line : lines) {
            String trimmedRight = line.replaceAll("\\s+$", "");
            if (trimmedRight.isBlank()) {
                blank++;
                continue;
            }
            if (started && blank > 0) {
                // 上一行已自带终止 \n，这里再补一个即「至多保留一个空行」
                out.append('\n');
            }
            started = true;
            blank = 0;
            out.append(trimmedRight).append('\n');
        }
        return out.toString().stripTrailing();
    }
}
