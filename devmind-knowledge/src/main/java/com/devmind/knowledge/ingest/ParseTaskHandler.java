package com.devmind.knowledge.ingest;

import com.devmind.attachment.service.AttachmentService;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import com.devmind.knowledge.repo.KnowledgeDocumentRevisionRepository;
import com.devmind.task.api.AsyncTaskHandler;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * knowledge.parse 解析任务（CAP-117 FR-04）：读取修订的原始附件 → FileParser 解析为完整
 * Markdown 正文 → 回填 content_markdown / source_sha256 / parse_status。
 * FileParseException（空解析/超限/不支持的类型）为业务拒绝类 → 终态 FAILED 不重试；
 * 其余异常（IO/临时错误）按任务重试策略重排，修订保持 PENDING 可被后续尝试覆盖。
 */
@Component
public class ParseTaskHandler implements AsyncTaskHandler {

    public static final String TYPE = "knowledge.parse";

    private final KnowledgeDocumentRevisionRepository revisionRepository;
    private final AttachmentService attachmentService;
    private final FileParser fileParser;
    private final ObjectMapper mapper;

    public ParseTaskHandler(KnowledgeDocumentRevisionRepository revisionRepository,
                            AttachmentService attachmentService,
                            FileParser fileParser,
                            ObjectMapper mapper) {
        this.revisionRepository = revisionRepository;
        this.attachmentService = attachmentService;
        this.fileParser = fileParser;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public String description() {
        return "知识库文档解析：附件 → 完整 Markdown 正文";
    }

    @Override
    public void execute(String payload, TaskContext ctx) throws Exception {
        JsonNode node = mapper.readTree(payload);
        Long revisionId = node.get("revisionId").asLong();
        KnowledgeDocumentRevision revision = revisionRepository.findById(revisionId)
                .orElseThrow(() -> new NonRetryableTaskException("修订不存在: " + revisionId));
        ctx.log("解析修订 " + revisionId + "（文档 " + revision.getDocumentId() + "）: "
                + revision.getSourceFileName());

        AttachmentService.RawAttachment raw = attachmentService.raw(revision.getSourceAttachmentId());
        try {
            String content = fileParser.parse(raw.path(), revision.getSourceFileName());
            String sha256 = sha256(raw.path());
            revision.setContentMarkdown(content);
            revision.setSourceSha256(sha256);
            revision.setParseStatus(KnowledgeDocumentRevision.PARSE_SUCCESS);
            revision.setParseError(null);
            revisionRepository.save(revision);
            ctx.log("解析成功: " + content.length() + " 字符");
        } catch (FileParseException e) {
            // 业务拒绝类（空解析/超限/类型不支持）：落 FAILED 状态后终态不重试
            markFailed(revision, e);
            ctx.log("解析失败（终态）: " + e.getCode() + ": " + e.getMessage());
            throw new NonRetryableTaskException(e.getCode() + ": " + e.getMessage(), e);
        }
    }

    private void markFailed(KnowledgeDocumentRevision revision, FileParseException e) {
        revision.setParseStatus(KnowledgeDocumentRevision.PARSE_FAILED);
        revision.setParseError(e.getCode() + ": " + e.getMessage());
        revisionRepository.save(revision);
    }

    private static String sha256(java.nio.file.Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = java.nio.file.Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 不可用", e);
        }
    }
}
