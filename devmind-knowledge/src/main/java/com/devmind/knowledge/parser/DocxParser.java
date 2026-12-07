package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/** DOCX：保留标题层级与表格；表格以「| 单元格 |」文本行进入正文。 */
@Component
public class DocxParser implements KnowledgeParser {

    @Override
    public String format() {
        return "DOCX";
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(bytes))) {
            StringBuilder body = new StringBuilder();
            List<Section> sections = new ArrayList<>();
            Section pending = null;
            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph p) {
                    String text = p.getText() == null ? "" : p.getText().strip();
                    if (text.isEmpty()) {
                        continue;
                    }
                    if (isHeading(p)) {
                        close(sections, pending, body.length());
                        pending = new Section("h" + (sections.size() + 1), text, "HEADING", body.length(), body.length());
                        body.append(text).append('\n');
                    } else {
                        body.append(text).append('\n');
                    }
                } else if (element instanceof XWPFTable table) {
                    for (XWPFTableRow row : table.getRows()) {
                        List<String> cells = new ArrayList<>();
                        for (XWPFTableCell cell : row.getTableCells()) {
                            cells.add(cell.getText() == null ? "" : cell.getText().strip().replace('\n', ' '));
                        }
                        body.append(String.join(" | ", cells)).append('\n');
                    }
                }
            }
            close(sections, pending, body.length());
            if (sections.isEmpty()) {
                sections.add(new Section("L1", "全文", "DOCUMENT", 0, body.length()));
            }
            return new ParsedDocument(body.toString(), sections, "SUCCEEDED", null);
        } catch (Exception e) {
            return ParsedDocument.failed("DOCX 解析失败: " + e.getMessage());
        }
    }

    private static void close(List<Section> sections, Section pending, int end) {
        if (pending != null) {
            sections.add(new Section(pending.ref(), pending.label(), pending.kind(), pending.start(), end));
        }
    }

    private static boolean isHeading(XWPFParagraph p) {
        String style = p.getStyle();
        return style != null && (style.toLowerCase().startsWith("heading") || style.startsWith("标题"));
    }
}
