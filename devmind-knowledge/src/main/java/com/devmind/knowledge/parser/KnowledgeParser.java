package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;

import java.util.List;

/**
 * CAP-119 FR-03：按格式解析可阅读正文与稳定原文定位。
 * 解析失败不抛到接收网关：由调用方把 status/error 落到 artifact。
 */
public interface KnowledgeParser {

    /** 大写的格式标识，如 PDF / DOCX / PPTX / XLSX / MD / TXT。 */
    String format();

    ParsedDocument parse(byte[] bytes, KnowledgeProperties props);

    record Section(String ref, String label, String kind, int start, int end) {
    }

    record ParsedDocument(String body, List<Section> sections, String status, String error) {
        public static ParsedDocument failed(String error) {
            return new ParsedDocument(null, List.of(), "FAILED", error);
        }
    }
}
