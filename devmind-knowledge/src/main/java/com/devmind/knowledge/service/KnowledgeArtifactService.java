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

    /** 基础解析产物列表（分析步骤产物按 step_run_id 单独读取，不混入解析历史）。 */
    public List<KnowledgeArtifactEntity> list(String revisionId) {
        return parsedArtifacts(revisionId);
    }

    /** 读取最新基础解析产物（含失败态，供页面展示错误并重试）。 */
    public Optional<KnowledgeArtifactEntity> latest(String revisionId) {
        return parsedArtifacts(revisionId).stream().findFirst();
    }

    /** 读取最近一次成功/部分成功的基础解析产物（证据定位用）。 */
    public Optional<KnowledgeArtifactEntity> latestReadable(String revisionId) {
        return parsedArtifacts(revisionId).stream()
                .filter(a -> !KnowledgeArtifactEntity.STATUS_FAILED.equals(a.getStatus()))
                .findFirst();
    }

    /** 读取某步骤最近一次产物（重试复用与视图展示用）。 */
    public Optional<KnowledgeArtifactEntity> stepArtifact(String stepRunId) {
        return artifacts.findFirstByStepRunIdOrderByCreatedAtDesc(stepRunId);
    }

    /**
     * FR-12 持久化步骤产物。产物归属资料修订并关联步骤执行；分析步骤产物不参与
     * 正文/目录读取（读取只取 {@link KnowledgeArtifactEntity#TYPE_PARSED_TEXT}）。
     */
    public KnowledgeArtifactEntity recordStepOutput(KnowledgeMaterialRevisionEntity revision,
                                                    String stepRunId, int attempts, String body,
                                                    String inputFingerprint) {
        Instant now = Instant.now();
        KnowledgeArtifactEntity artifact = new KnowledgeArtifactEntity();
        artifact.setId(KnowledgeIds.of("art"));
        artifact.setRevisionId(revision.getId());
        artifact.setStepRunId(stepRunId);
        artifact.setArtifactType(KnowledgeArtifactEntity.TYPE_ANALYSIS_STEP);
        artifact.setStructureVersion(KnowledgeArtifactEntity.STRUCTURE_VERSION);
        artifact.setBody(body == null ? "{}" : body);
        artifact.setOutlineJson("{}");
        artifact.setStatus(KnowledgeArtifactEntity.STATUS_SUCCEEDED);
        artifact.setInputDigest(inputFingerprint);
        artifact.setAttemptCount(attempts);
        artifact.setCreatedAt(now);
        artifact.setUpdatedAt(now);
        return artifacts.save(artifact);
    }

    private List<KnowledgeArtifactEntity> parsedArtifacts(String revisionId) {
        return artifacts.findByRevisionIdOrderByCreatedAtDesc(revisionId).stream()
                .filter(a -> KnowledgeArtifactEntity.TYPE_PARSED_TEXT.equals(a.getArtifactType()))
                .toList();
    }

    private int previousAttempts(String revisionId) {
        return parsedArtifacts(revisionId).stream()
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
