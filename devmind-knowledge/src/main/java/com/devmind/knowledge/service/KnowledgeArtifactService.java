package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeArtifactEntity;
import com.devmind.knowledge.model.KnowledgeMaterialRevisionEntity;
import com.devmind.knowledge.parser.KnowledgeParser;
import com.devmind.knowledge.parser.KnowledgeParserRegistry;
import com.devmind.knowledge.repo.KnowledgeArtifactRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * CAP-119 FR-03：静态加工。解析失败/部分解析只落 artifact 与修订状态，不影响接收回执；
 * 重试新增尝试而不改写历史证据（旧 artifact 保留，读取取最新成功产物）。
 */
@Service
public class KnowledgeArtifactService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeArtifactService.class);

    private final KnowledgeArtifactRepository artifacts;
    private final KnowledgeMaterialRevisionRepository revisions;
    private final KnowledgeParserRegistry parsers;
    private final ObjectMapper mapper;

    public KnowledgeArtifactService(KnowledgeArtifactRepository artifacts,
                                    KnowledgeMaterialRevisionRepository revisions,
                                    KnowledgeParserRegistry parsers,
                                    ObjectMapper mapper) {
        this.artifacts = artifacts;
        this.revisions = revisions;
        this.parsers = parsers;
        this.mapper = mapper;
    }

    /** 解析并保存产物；返回最新产物。bytes 为原件/文本快照的实际字节。 */
    public KnowledgeArtifactEntity parse(KnowledgeMaterialRevisionEntity revision, byte[] bytes) {
        Instant now = Instant.now();
        KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
        artifact.setId(KnowledgeIds.of("art"));
        artifact.setRevisionId(revision.getId());
        artifact.setInputDigest(revision.getContentDigest());
        artifact.setAttemptCount(previousAttempts(revision.getId()) + 1);
        artifact.setCreatedAt(now);
        artifact.setUpdatedAt(now);

        Optional<KnowledgeParser.ParsedDocument> parsed;
        try {
            parsed = parsers.parse(revision.getFormat(), bytes);
        } catch (RuntimeException e) {
            log.warn("知识解析器异常: revisionId={} format={} err={}",
                    revision.getId(), revision.getFormat(), e.getMessage());
            parsed = Optional.empty();
        }
        if (parsed.isEmpty()) {
            artifact.setStatus(KnowledgeArtifactEntity.STATUS_FAILED);
            artifact.setError("不支持的格式或解析器缺席: " + revision.getFormat());
            artifact.setBody("");
            artifact.setOutlineJson("[]");
            revision.setParseStatus(KnowledgeMaterialRevisionEntity.PARSE_FAILED);
        } else {
            KnowledgeParser.ParsedDocument doc = parsed.get();
            boolean failed = "FAILED".equals(doc.status());
            artifact.setStatus(failed ? KnowledgeArtifactEntity.STATUS_FAILED
                    : "PARTIAL".equals(doc.status()) ? KnowledgeArtifactEntity.STATUS_PARTIAL
                    : KnowledgeArtifactEntity.STATUS_SUCCEEDED);
            artifact.setError(doc.error());
            artifact.setBody(doc.body() == null ? "" : doc.body());
            artifact.setOutlineJson(outlineJson(doc.sections()));
            revision.setParseStatus(failed ? KnowledgeMaterialRevisionEntity.PARSE_FAILED
                    : "PARTIAL".equals(doc.status()) ? KnowledgeMaterialRevisionEntity.PARSE_PARTIAL
                    : KnowledgeMaterialRevisionEntity.PARSE_PARSED);
        }
        revisions.save(revision);
        return artifacts.save(artifact);
    }

    public List<KnowledgeArtifactEntity> list(String revisionId) {
        return artifacts.findByRevisionIdOrderByCreatedAtDesc(revisionId);
    }

    /** 读取最新产物（含失败态，供页面展示错误并重试）。 */
    public Optional<KnowledgeArtifactEntity> latest(String revisionId) {
        return artifacts.findByRevisionIdOrderByCreatedAtDesc(revisionId).stream().findFirst();
    }

    /** 读取最近一次成功/部分成功产物（证据定位用）。 */
    public Optional<KnowledgeArtifactEntity> latestReadable(String revisionId) {
        return artifacts.findByRevisionIdOrderByCreatedAtDesc(revisionId).stream()
                .filter(a -> !KnowledgeArtifactEntity.STATUS_FAILED.equals(a.getStatus()))
                .findFirst();
    }

    private int previousAttempts(String revisionId) {
        return (int) artifacts.findByRevisionIdOrderByCreatedAtDesc(revisionId).stream()
                .mapToInt(KnowledgeArtifactEntity::getAttemptCount).max().orElse(0);
    }

    private String outlineJson(List<KnowledgeParser.Section> sections) {
        ArrayNode arr = mapper.createArrayNode();
        for (KnowledgeParser.Section s : sections) {
            ObjectNode node = mapper.createObjectNode();
            node.put("ref", s.ref());
            node.put("label", s.label());
            node.put("kind", s.kind());
            node.put("start", s.start());
            node.put("end", s.end());
            arr.add(node);
        }
        return mapper.writeValueAsString(arr);
    }
}
