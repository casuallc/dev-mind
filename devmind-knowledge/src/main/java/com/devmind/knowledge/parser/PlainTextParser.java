package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.springframework.stereotype.Component;

/** TXT：按行分块保留行号定位。 */
@Component
public class PlainTextParser implements KnowledgeParser {

    private final MarkdownParser markdown;

    public PlainTextParser(MarkdownParser markdown) {
        this.markdown = markdown;
    }

    @Override
    public String format() {
        return "TXT";
    }

    @Override
    public ParsedDocument parse(byte[] bytes, KnowledgeProperties props) {
        return markdown.parsePlain(bytes);
    }
}
