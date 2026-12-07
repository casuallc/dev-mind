package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/** PPTX：按页保留可读文本与备注，sN 页号定位。 */
@Component
public class PptxParser implements KnowledgeParser {

    @Override
    public String format() {
        return "PPTX";
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        try (XMLSlideShow show = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
            List<XSLFSlide> slides = show.getSlides();
            int pages = Math.min(slides.size(), props.getMaxSlides());
            StringBuilder body = new StringBuilder();
            List<Section> sections = new ArrayList<>();
            for (int i = 0; i < pages; i++) {
                XSLFSlide slide = slides.get(i);
                String label = "第 " + (i + 1) + " 页";
                if (!body.isEmpty()) {
                    body.append("\n\n");
                }
                int start = body.length();
                body.append("【").append(label).append("】\n");
                for (XSLFShape shape : slide.getShapes()) {
                    if (shape instanceof XSLFTextShape text) {
                        String value = text.getText();
                        if (value != null && !value.isBlank()) {
                            body.append(value.strip()).append('\n');
                        }
                    }
                }
                XSLFNotes notes = slide.getNotes();
                if (notes != null) {
                    for (XSLFShape shape : notes.getShapes()) {
                        if (shape instanceof XSLFTextShape text) {
                            String value = text.getText();
                            if (value != null && !value.isBlank()) {
                                body.append("备注: ").append(value.strip()).append('\n');
                            }
                        }
                    }
                }
                sections.add(new Section("s" + (i + 1), label, "SLIDE", start, body.length()));
            }
            String status = slides.size() > pages ? "PARTIAL" : "SUCCEEDED";
            String error = slides.size() > pages
                    ? "PPTX 共 " + slides.size() + " 页，超过上限 " + pages + " 页，仅解析前 " + pages + " 页"
                    : null;
            return new ParsedDocument(body.toString(), sections, status, error);
        } catch (Exception e) {
            return ParsedDocument.failed("PPTX 解析失败: " + e.getMessage());
        }
    }
}
