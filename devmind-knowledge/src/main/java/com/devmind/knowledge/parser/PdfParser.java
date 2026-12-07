package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** PDF：按页产出正文与 pN 页码定位；扫描页无文本时保留空页并标记部分解析。 */
@Component
public class PdfParser implements KnowledgeParser {

    @Override
    public String format() {
        return "PDF";
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        try (PDDocument doc = Loader.loadPDF(bytes)) {
            int total = doc.getNumberOfPages();
            int pages = Math.min(total, props.getMaxPdfPages());
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            StringBuilder body = new StringBuilder();
            List<Section> sections = new ArrayList<>();
            boolean emptyPage = false;
            for (int page = 1; page <= pages; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(doc).replace("\r\n", "\n").replace('\r', '\n');
                if (text.isBlank()) {
                    emptyPage = true;
                }
                if (!body.isEmpty()) {
                    body.append("\n\n");
                }
                int start = body.length();
                String label = "第 " + page + " 页";
                body.append("【").append(label).append("】\n").append(text.stripTrailing());
                sections.add(new Section("p" + page, label, "PAGE", start, body.length()));
            }
            String status = total > pages || emptyPage ? "PARTIAL" : "SUCCEEDED";
            String error = null;
            if (total > pages) {
                error = "PDF 共 " + total + " 页，超过上限 " + pages + " 页，仅解析前 " + pages + " 页";
            } else if (emptyPage) {
                error = "存在无文本层页面（扫描页/图片页），需人工转写";
            }
            return new ParsedDocument(body.toString(), sections, status, error);
        } catch (Exception e) {
            return ParsedDocument.failed("PDF 解析失败: " + e.getMessage());
        }
    }
}
