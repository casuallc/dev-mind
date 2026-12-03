package com.devmind.knowledge.service;

import com.devmind.attachment.model.AttachmentEntity;
import com.devmind.attachment.service.AttachmentService;
import com.devmind.attachment.dto.AttachmentView;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.DocumentView;
import com.devmind.knowledge.dto.RevisionView;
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
public class KnowledgeDocumentService {

    private static final Set<String> DOC_TYPES = Set.of("SOP", "GUIDE", "REFERENCE", "FAQ", "CASE", "OTHER");

    private final KnowledgeDocumentRepository documentRepository;
    private final KnowledgeDocumentRevisionRepository revisionRepository;
    private final KnowledgeDomainService domainService;
    private final AttachmentService attachmentService;
    private final AsyncTaskService asyncTaskService;
    private final KnowledgeProperties props;
    private final ObjectMapper mapper;

    public KnowledgeDocumentService(KnowledgeDocumentRepository documentRepository,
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

    // ---------------- 修订（FR-06） ----------------

    private static final Set<String> REVISABLE_STATUSES = Set.of(
            KnowledgeDocument.STATUS_DRAFT, KnowledgeDocument.STATUS_ACTIVE,
            KnowledgeDocument.STATUS_DISABLED);

    /** 文件修订：新附件 PRIVATE + 异步解析；发布后修订回 DRAFT 走新一轮审核。 */
    public RevisionView createFileRevision(Long documentId, MultipartFile file,
                                                                     String changeNote, String applicabilityMode,
                                                                     String actor) {
        KnowledgeDocument doc = requireRevisable(documentId);
        if (file == null || file.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文件为空");
        }
        if (file.getSize() > props.getUpload().getMaxFileBytes()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文件超过上限 " + props.getUpload().getMaxFileBytes() + " 字节");
        }
        String fileName = file.getOriginalFilename() == null ? "unknown" : file.getOriginalFilename();
        AttachmentView attachment = attachmentService.upload(file, AttachmentEntity.SCOPE_PRIVATE,
                "知识库文档源文件: " + doc.getTitle());
        KnowledgeDocumentRevision revision = nextRevision(doc, changeNote,
                normalizeApplicability(applicabilityMode), actor);
        revision.setSourceAttachmentId(attachment.attachmentId());
        revision.setSourceFileName(fileName);
        revision.setParseStatus(KnowledgeDocumentRevision.PARSE_PENDING);
        revisionRepository.save(revision);
        promoteToCurrent(doc, revision);
        submitParseTask(revision.getId());
        return RevisionView.from(revision);
    }

    /** Markdown 直接修订：正文即时入库，不走解析管线。 */
    public RevisionView createMarkdownRevision(Long documentId,
                                                                         String contentMarkdown,
                                                                         String changeNote,
                                                                         String applicabilityMode,
                                                                         String actor) {
        KnowledgeDocument doc = requireRevisable(documentId);
        if (contentMarkdown == null || contentMarkdown.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "正文不能为空");
        }
        if (contentMarkdown.length() > props.getUpload().getMaxParsedChars()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "正文超过上限 " + props.getUpload().getMaxParsedChars() + " 字符（请拆分文档）");
        }
        KnowledgeDocumentRevision revision = nextRevision(doc, changeNote,
                normalizeApplicability(applicabilityMode), actor);
        revision.setContentMarkdown(contentMarkdown);
        revision.setParseStatus(KnowledgeDocumentRevision.PARSE_SUCCESS);
        revisionRepository.save(revision);
        promoteToCurrent(doc, revision);
        return RevisionView.from(revision);
    }

    private KnowledgeDocument requireRevisable(Long documentId) {
        KnowledgeDocument doc = requireDocument(documentId);
        if (!REVISABLE_STATUSES.contains(doc.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "当前状态不可修订: " + doc.getStatus() + "（审核中请先完成审核，归档为终态）");
        }
        return doc;
    }

    private KnowledgeDocumentRevision nextRevision(KnowledgeDocument doc, String changeNote,
                                                   String applicabilityMode, String actor) {
        int seq = revisionRepository.findTopByDocumentIdOrderByRevisionSeqDesc(doc.getId())
                .map(KnowledgeDocumentRevision::getRevisionSeq).orElse(0) + 1;
        KnowledgeDocumentRevision revision = new KnowledgeDocumentRevision();
        revision.setDocumentId(doc.getId());
        revision.setRevisionSeq(seq);
        // 标签走 V1.x 递增：首修订（seq=1）V1.0，次修订 V1.1，依序递增
        revision.setRevisionLabel("V1." + (seq - 1));
        revision.setApplicabilityMode(applicabilityMode);
        revision.setChangeNote(blankToNull(changeNote));
        revision.setCreatedBy(actor);
        revision.setCreatedAt(Instant.now());
        return revision;
    }

    /** 新修订成为当前修订；非草稿文档回 DRAFT 重新走审核。 */
    private void promoteToCurrent(KnowledgeDocument doc, KnowledgeDocumentRevision revision) {
        doc.setCurrentRevisionId(revision.getId());
        if (!KnowledgeDocument.STATUS_DRAFT.equals(doc.getStatus())) {
            doc.setStatus(KnowledgeDocument.STATUS_DRAFT);
            doc.setPublishedAt(null);
        }
        doc.setUpdatedAt(Instant.now());
        documentRepository.save(doc);
    }

    // ---------------- 生命周期（FR-09） ----------------

    /** 提交审核：DRAFT → PENDING_REVIEW；当前修订须解析成功。 */
    public DocumentView submitForReview(Long documentId) {
        KnowledgeDocument doc = requireDocument(documentId);
        requireStatus(doc, KnowledgeDocument.STATUS_DRAFT);
        KnowledgeDocumentRevision current = requireCurrentRevision(doc);
        if (!KnowledgeDocumentRevision.PARSE_SUCCESS.equals(current.getParseStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "当前修订解析状态为 " + current.getParseStatus() + "，解析成功后方可提交审核");
        }
        doc.setStatus(KnowledgeDocument.STATUS_PENDING_REVIEW);
        doc.setUpdatedAt(Instant.now());
        documentRepository.save(doc);
        return DocumentView.from(doc);
    }

    /** 审核：PENDING_REVIEW → 通过 ACTIVE（质量置 VERIFIED、源文件转 SHARED）/ 退回 DRAFT。 */
    public DocumentView review(Long documentId, boolean approve) {
        KnowledgeDocument doc = requireDocument(documentId);
        requireStatus(doc, KnowledgeDocument.STATUS_PENDING_REVIEW);
        if (approve) {
            doc.setStatus(KnowledgeDocument.STATUS_ACTIVE);
            doc.setQualityStatus(KnowledgeDocument.QUALITY_VERIFIED);
            doc.setPublishedAt(Instant.now());
            publishCurrentAttachment(doc);
        } else {
            doc.setStatus(KnowledgeDocument.STATUS_DRAFT);
        }
        doc.setUpdatedAt(Instant.now());
        documentRepository.save(doc);
        return DocumentView.from(doc);
    }

    /** 状态变更：ACTIVE↔DISABLED / 任意非归档 → ARCHIVED（终态）。 */
    public DocumentView changeStatus(Long documentId, String target) {
        KnowledgeDocument doc = requireDocument(documentId);
        String current = doc.getStatus();
        boolean allowed = switch (target) {
            case KnowledgeDocument.STATUS_DISABLED -> KnowledgeDocument.STATUS_ACTIVE.equals(current);
            case KnowledgeDocument.STATUS_ACTIVE -> KnowledgeDocument.STATUS_DISABLED.equals(current);
            case KnowledgeDocument.STATUS_ARCHIVED -> !KnowledgeDocument.STATUS_ARCHIVED.equals(current);
            default -> false;
        };
        if (!allowed) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "状态不可迁移: " + current + " → " + target);
        }
        doc.setStatus(target);
        doc.setUpdatedAt(Instant.now());
        documentRepository.save(doc);
        return DocumentView.from(doc);
    }

    /** 基本信息编辑：DRAFT/ACTIVE/DISABLED 可改（ARCHIVED/PENDING_REVIEW 锁定）。 */
    public DocumentView update(Long documentId, String title, String summary, String docType) {
        KnowledgeDocument doc = requireRevisable(documentId);
        if (title != null && !title.isBlank()) {
            doc.setTitle(title.trim());
        }
        if (summary != null) {
            doc.setSummary(blankToNull(summary));
        }
        if (docType != null && !docType.isBlank()) {
            doc.setDocType(normalizeDocType(docType));
        }
        doc.setUpdatedAt(Instant.now());
        documentRepository.save(doc);
        return DocumentView.from(doc);
    }

    /** 重解析：仅 FAILED 修订可重投；PENDING 表示任务在跑，SUCCESS 无意义。 */
    public RevisionView reparse(Long revisionId) {
        KnowledgeDocumentRevision revision = revisionRepository.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "修订不存在: " + revisionId));
        if (revision.getSourceAttachmentId() == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "Markdown 直接修订无源文件，无需解析");
        }
        if (!KnowledgeDocumentRevision.PARSE_FAILED.equals(revision.getParseStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "仅解析失败的修订可重解析（当前: " + revision.getParseStatus() + "）");
        }
        revision.setParseStatus(KnowledgeDocumentRevision.PARSE_PENDING);
        revision.setParseError(null);
        revisionRepository.save(revision);
        submitParseTask(revisionId);
        return RevisionView.from(revision);
    }

    public KnowledgeDocument requireDocument(Long id) {
        return documentRepository.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + id));
    }

    private KnowledgeDocumentRevision requireCurrentRevision(KnowledgeDocument doc) {
        if (doc.getCurrentRevisionId() == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "文档无当前修订: " + doc.getId());
        }
        return revisionRepository.findById(doc.getCurrentRevisionId())
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "当前修订不存在: " + doc.getCurrentRevisionId()));
    }

    /** 发布时把当前修订的源文件附件从 PRIVATE 转 SHARED（平台动作，见 AttachmentService#updateScopeSystem）。 */
    private void publishCurrentAttachment(KnowledgeDocument doc) {
        KnowledgeDocumentRevision current = requireCurrentRevision(doc);
        if (current.getSourceAttachmentId() != null) {
            attachmentService.updateScopeSystem(current.getSourceAttachmentId(),
                    AttachmentEntity.SCOPE_SHARED);
        }
    }

    private static void requireStatus(KnowledgeDocument doc, String expected) {
        if (!expected.equals(doc.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "文档状态须为 " + expected + "（当前: " + doc.getStatus() + "）");
        }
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
