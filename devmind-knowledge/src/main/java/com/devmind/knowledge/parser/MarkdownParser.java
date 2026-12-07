package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** MD/TXT：保留标题层级；TXT 无标题时按 100 行分块保留行号定位。 */
@Component
public class MarkdownParser implements KnowledgeParser {

    private static final Pattern HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*\\s*$");
    private static final int TXT_BLOCK_LINES = 100;

    @Override
    public String format() {
        return "MD";
    }

    public String textFormat() {
        return "TXT";
    }

    public ParsedDocument parseText(byte[] bytes) {
        TextDecoder.Decoded decoded = TextDecoder.decode(bytes);
        String text = decoded.text().replace("\r\n", "\n").replace('\r', '\n');
        List<Section> headings = new ArrayList<>();
        int[] lineStarts = lineStarts(text);
        for (int i = 0; i < lineStarts.length; i++) {
            int start = lineStarts[i];
            int end = i + 1 < lineStarts.length ? lineStarts[i + 1] : text.length();
            String line = text.substring(start, end).stripTrailing();
            Matcher m = HEADING.matcher(line);
            if (m.matches()) {
                headings.add(new Section("L" + (i + 1), m.group(2).trim(), "HEADING", start, end));
            }
        }
        List<Section> sections = new ArrayList<>();
        if (headings.isEmpty()) {
            sections.add(new Section("L1", "全文", "DOCUMENT", 0, text.length()));
        } else {
            for (int i = 0; i < headings.size(); i++) {
                Section h = headings.get(i);
                int end = i + 1 < headings.size() ? headings.get(i + 1).start() : text.length();
                sections.add(new Section(h.ref(), h.label(), "HEADING", h.start(), end));
            }
        }
        return new ParsedDocument(text, sections, decoded.partial() ? "PARTIAL" : "SUCCEEDED",
                decoded.partial() ? "非 UTF-8 文本已按 GB18030 解码，部分字符可能不准确" : null);
    }

    /** TXT 无标题层级：按行分块，ref=L{起始行号}，便于行号证据定位。 */
    public ParsedDocument parsePlain(byte[] bytes) {
        TextDecoder.Decoded decoded = TextDecoder.decode(bytes);
        String text = decoded.text().replace("\r\n", "\n").replace('\r', '\n');
        int[] lineStarts = lineStarts(text);
        List<Section> sections = new ArrayList<>();
        int line = 0;
        while (line < lineStarts.length) {
            int startLine = line;
            int endLine = Math.min(lineStarts.length, line + TXT_BLOCK_LINES);
            int start = lineStarts[startLine];
            int end = endLine < lineStarts.length ? lineStarts[endLine] : text.length();
            sections.add(new Section("L" + (startLine + 1),
                    "第 " + (startLine + 1) + "-" + endLine + " 行", "LINES", start, end));
            line = endLine;
        }
        if (sections.isEmpty()) {
            sections.add(new Section("L1", "全文", "DOCUMENT", 0, text.length()));
        }
        return new ParsedDocument(text, sections, decoded.partial() ? "PARTIAL" : "SUCCEEDED",
                decoded.partial() ? "非 UTF-8 文本已按 GB18030 解码，部分字符可能不准确" : null);
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        return parseText(bytes);
    }

    static int[] lineStarts(String text) {
        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n' && i + 1 < text.length()) {
                starts.add(i + 1);
            }
        }
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }
}
