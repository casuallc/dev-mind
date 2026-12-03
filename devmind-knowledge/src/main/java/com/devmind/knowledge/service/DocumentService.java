package com.devmind.knowledge.service;

import com.devmind.attachment.model.AttachmentEntity;
import com.devmind.attachment.service.AttachmentService;
import com.devmind.attachment.dto.AttachmentView;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.DocumentView;
import com.devmind.knowledge.model.KnowledgeDocument;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import com.devmind.knowledge.repo.KnowledgeDocumentRepository;
import com.devmind.knowledge.repo.KnowledgeDocumentRevisionRepository;
import com.devmind.task.service.AsyncTaskService;
import com.devmind.task.api.TaskOptions;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;

/** 知识文档服务（CAP-117 M1）：上传建档（DRAFT + 首修订 PENDING）→ 异步解析。 */
@Service
public class DocumentService {

    private static final Set<String> DOC_TYPES = Set.of("SOP", "GUIDE", "REFERENCE", "FAQ", "CASE", "OTHER");

    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentRevisionRepository revisionRepository;
    private final KnowledgeDomainService domainService;
    private final AttachmentService attachmentService;
    private final AsyncTaskService asyncTaskService;
    private final KnowledgeProperties props;
    private final ObjectMapper mapper;

    public DocumentService(KnowledgeDocumentRepository documentRepository,
                           KnowledgeDocumentRevisionRepository revisionRepository,
                           KnowledgeDomainService domainService,
                           AttachmentService attachmentService,
                           AsyncTaskService asyncTaskService,
                           KnowledgeProperties props,
                           ObjectMapper mapper) {
        this.documentRepository = documentRepository;
        this.revisionRepository = revisionRepository;
        this.domainService = domainService;
        this.attachmentService = attachmentService;
        this.asyncTaskService = asyncTaskService;
        this.props = props;
        this.mapper = mapper;
    }

    /** 上传建档：附件 PRIVATE（草稿私有）→ 文档 DRAFT + 首修订 PENDING → 提交解析任务。 */
    public DocumentView upload(MultipartFile file, Long domainId, String title, String summary,
                               String docType, String applicabilityMode, String actor) {
        domainService.require(domainId);
        if (file == null || file.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文件为空");
        }
        if (file.getSize() > props.getUpload().getMaxFileBytes()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文件超过上限 " + props.getUpload().getMaxFileBytes() + " 字节");
        }
        String fileName = file.getOriginalFilename() == null ? "unknown" : file.getOriginalFilename();
        String finalTitle = title == null || title.isBlank() ? stripExtension(fileName) : title.trim();
        String finalDocType = normalizeDocType(docType);
        String finalApplicability = normalizeApplicability(applicabilityMode);

        AttachmentView attachment = attachmentService.upload(file, AttachmentEntity.SCOPE_PRIVATE,
                "知识库文档源文件: " + finalTitle);

        Instant now = Instant.now();
        KnowledgeDocument doc = new KnowledgeDocument();
        doc.setDomainId(domainId);
        doc.setTitle(finalTitle);
        doc.setSummary(blankToNull(summary));
        doc.setDocType(finalDocType);
        doc.setStatus(KnowledgeDocument.STATUS_DRAFT);
        doc.setQualityStatus(KnowledgeDocument.QUALITY_UNREVIEWED);
        doc.setAuthor(actor);
        doc.setCreatedAt(now);
        doc.setUpdatedAt(now);
        documentRepository.save(doc);

        KnowledgeDocumentRevision revision = new KnowledgeDocumentRevision();
        revision.setDocumentId(doc.getId());
        revision.setRevisionSeq(1);
        revision.setRevisionLabel("V1.0");
        revision.setSourceAttachmentId(attachment.attachmentId());
        revision.setSourceFileName(fileName);
        revision.setParseStatus(KnowledgeDocumentRevision.PARSE_PENDING);
        revision.setApplicabilityMode(finalApplicability);
        revision.setCreatedBy(actor);
        revision.setCreatedAt(now);
        revisionRepository.save(revision);

        doc.setCurrentRevisionId(revision.getId());
        documentRepository.save(doc);

        submitParseTask(revision.getId());
        return DocumentView.from(doc);
    }

    /** 提交解析任务（reparse 复用同一入口）。 */
    public void submitParseTask(Long revisionId) {
        ObjectNode payload = mapper.createObjectNode();
        payload.put("revisionId", revisionId);
        asyncTaskService.submit(com.devmind.knowledge.ingest.ParseTaskHandler.TYPE,
                payload.toString(),
                TaskOptions.builder()
                        .name("knowledge.parse revision " + revisionId)
                        .retryMaxAttempts(props.getParse().getRetryMaxAttempts())
                        .timeoutMs(props.getParse().getTimeoutMs())
                        .build());
    }

    public KnowledgeDocument requireDocument(Long id) {
        return documentRepository.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + id));
    }

    private static String normalizeDocType(String docType) {
        if (docType == null || docType.isBlank()) {
            return KnowledgeDocument.TYPE_OTHER;
        }
        String t = docType.trim().toUpperCase(Locale.ROOT);
        if (!DOC_TYPES.contains(t)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文档类型须为 SOP/GUIDE/REFERENCE/FAQ/CASE/OTHER");
        }
        return t;
    }

    private static String normalizeApplicability(String mode) {
        if (mode == null || mode.isBlank()) {
            return KnowledgeDocumentRevision.APP_GENERAL;
        }
        String m = mode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(KnowledgeDocumentRevision.APP_GENERAL, KnowledgeDocumentRevision.APP_UNKNOWN,
                KnowledgeDocumentRevision.APP_SPECIFIED).contains(m)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "适用性模式须为 GENERAL/UNKNOWN/SPECIFIED");
        }
        return m;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot <= 0 ? fileName : fileName.substring(0, dot);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
