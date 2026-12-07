package com.devmind.knowledge.parser;

import com.devmind.knowledge.config.KnowledgeProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 格式 → 解析器注册表；不支持的格式返回 empty（网关在登记前已按白名单拒绝）。 */
@Component
public class KnowledgeParserRegistry {

    private final Map<String, KnowledgeParser> parsers = new LinkedHashMap<>();
    private final KnowledgeProperties props;

    public KnowledgeParserRegistry(List<KnowledgeParser> found, KnowledgeProperties props) {
        this.props = props;
        for (KnowledgeParser parser : found) {
            parsers.put(parser.format().toUpperCase(), parser);
        }
    }

    public Optional<KnowledgeParser.ParsedDocument> parse(String format, byte[] bytes) {
        KnowledgeParser parser = parsers.get(format == null ? "" : format.toUpperCase());
        return parser == null ? Optional.empty() : Optional.of(parser.parse(bytes, props));
    }

    public boolean supports(String format) {
        return parsers.containsKey(format == null ? "" : format.toUpperCase());
    }

    public KnowledgeProperties properties() {
        return props;
    }
}
