package com.devmind.docs;

import com.devmind.auth.IdentityService;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.docs.config.DocsProperties;
import com.devmind.docs.dto.DiffView;
import com.devmind.docs.dto.DocDetail;
import com.devmind.docs.dto.DocRequest;
import com.devmind.docs.dto.DocView;
import com.devmind.docs.dto.DocUpdateRequest;
import com.devmind.docs.dto.DocVersionView;
import com.devmind.docs.dto.DocViews;
import com.devmind.docs.dto.SaveVersionRequest;
import com.devmind.docs.dto.TemplateView;
import com.devmind.docs.model.DocumentEntity;
import com.devmind.docs.model.DocumentVersionEntity;
import com.devmind.docs.repo.DocumentRepository;
import com.devmind.docs.repo.DocumentVersionRepository;
import com.devmind.docs.util.TextDiff;
import com.devmind.project.ProjectService;
import com.devmind.project.RequirementService;
import com.devmind.project.WorkItemService;
import com.devmind.project.authz.ProjectQueryScope;
import com.devmind.project.model.RequirementEntity;
import com.devmind.project.model.WorkItemEntity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 文档管理核心（CAP-03）：文档 CRUD + 版本化 + 状态机 + 检索 + 模板。
 * 正文存 {@code document_versions.content_md}（DB 即唯一副本，无外部文件同步）。
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    private static final Set<String> KINDS = Set.of("requirement", "design", "analysis", "api-suite", "report");
    private static final Set<String> ACTIONS = Set.of("submit", "freeze", "unfreeze");

    private final IdentityService identityService;
    private final DocumentRepository docRepo;
    private final DocumentVersionRepository verRepo;
    private final ProjectService projectService;
    private final RequirementService requirementService;
    private final WorkItemService workItemService;
    private final DocsProperties props;
    private final AuthorizationService authz;
    private final ProjectQueryScope queryScope;

    public DocumentService(DocumentRepository docRepo,
                           DocumentVersionRepository verRepo,
                           ProjectService projectService,
                           RequirementService requirementService,
                           WorkItemService workItemService,
                           DocsProperties props,
                           IdentityService identityService,
                           AuthorizationService authz,
                           ProjectQueryScope queryScope) {
        this.identityService = identityService;
        this.docRepo = docRepo;
        this.verRepo = verRepo;
        this.projectService = projectService;
        this.requirementService = requirementService;
        this.workItemService = workItemService;
        this.props = props;
        this.authz = authz;
        this.queryScope = queryScope;
    }

    // ---------------- 列表 / 详情 ----------------

    public List<DocView> list(String kind, String projectId, String status, String tag) {
        // CAP-108 M2：指定项目 → 入口即判项目可读；全局列表 → 按可读项目范围过滤（全局文档恒保留）
        if (projectId != null && !projectId.isBlank()) {
            requireIfContext("doc.read", ResourceTarget.project(projectId));
        }
        Set<String> scope = readableScope();
        // 主查询沿用优先级取一个 repo 方法，其余维度内存合取过滤
        // （原为三选一互斥 if/else，前端同时传 kind+status 时 status 被静默吞掉，FR-09 修正）
        List<DocumentEntity> list;
        if (kind != null && !kind.isBlank()) {
            list = docRepo.findByKindOrderByCreatedAtDesc(kind);
        } else if (projectId != null && !projectId.isBlank()) {
            list = docRepo.findByProjectIdOrderByCreatedAtDesc(projectId);
        } else if (status != null && !status.isBlank()) {
            list = docRepo.findByStatusOrderByCreatedAtDesc(status);
        } else {
            list = docRepo.findAllByOrderByCreatedAtDesc();
        }
        return list.stream()
                .filter(e -> kind == null || kind.isBlank() || kind.equals(e.getKind()))
                .filter(e -> projectId == null || projectId.isBlank() || projectId.equals(e.getProjectId()))
                .filter(e -> status == null || status.isBlank() || status.equals(e.getStatus()))
                .filter(e -> tag == null || tag.isBlank() || hasTag(e, tag))
                .filter(e -> scope == null || e.getProjectId() == null || scope.contains(e.getProjectId()))
                .map(DocViews::doc).toList();
    }

    /** 标签过滤（FR-09）：单值、切分后精确匹配、忽略大小写。 */
    private boolean hasTag(DocumentEntity e, String tag) {
        return DocViews.splitTags(e.getTags()).stream().anyMatch(t -> t.equalsIgnoreCase(tag.strip()));
    }

    public DocDetail get(Long id, Integer version) {
        DocumentEntity e = requireDoc(id);
        requireDocRead(e);
        DocumentVersionEntity v = version == null
                ? requireLatest(id)
                : verRepo.findByDocumentIdAndVersionNo(id, version)
                        .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "版本不存在: v" + version));
        return DocViews.detail(e, v);
    }

    public List<DocVersionView> versions(Long id) {
        DocumentEntity e = requireDoc(id);
        requireDocRead(e);
        return verRepo.findByDocumentIdOrderByVersionNoDesc(id).stream()
                .map(DocViews::version).toList();
    }

    /** CAP-37：需求下某 kind 最新一份文档的详情（含 contentMd），流程引擎注入下游会话 spec 用。 */
    public java.util.Optional<DocDetail> findLatestByKind(String requirementId, String kind) {
        return docRepo.findFirstByRequirementIdAndKindOrderByCreatedAtDesc(requirementId, kind)
                .map(e -> get(e.getId(), null));
    }

    // ---------------- 创建 / 保存版本 ----------------

    @Transactional
    public DocDetail create(DocRequest req) {
        if (req.title() == null || req.title().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文档标题必填");
        }
        String kind = req.kind() == null || req.kind().isBlank() ? "requirement" : req.kind();
        if (!KINDS.contains(kind)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "kind 必须是 requirement/design/analysis/api-suite/report");
        }
        if (req.projectId() != null && !req.projectId().isBlank()) {
            projectService.requireProject(req.projectId()); // 存在性校验（FR-01 归属）
        }
        // CAP-13 关联约定：workItemId/requirementId 升级为外键语义；projectId 空时反推，不一致时报错
        String projectId = blankToNull(req.projectId());
        String requirementId = blankToNull(req.requirementId());
        if (req.workItemId() != null && !req.workItemId().isBlank()) {
            WorkItemEntity workItem = workItemService.requireById(req.workItemId());
            if (requirementId == null) {
                requirementId = workItem.getRequirementId();
            } else if (!requirementId.equals(workItem.getRequirementId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "工作单元 " + req.workItemId() + " 不属于需求 " + requirementId);
            }
            if (projectId == null) {
                projectId = workItem.getProjectId();
            } else if (!projectId.equals(workItem.getProjectId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "工作单元 " + req.workItemId() + " 不属于项目 " + projectId);
            }
        }
        if (requirementId != null) {
            RequirementEntity requirement = requirementService.requireById(requirementId);
            if (projectId == null) {
                projectId = requirement.getProjectId();
            } else if (!projectId.equals(requirement.getProjectId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "需求 " + requirementId + " 不属于项目 " + projectId);
            }
        }
        // CAP-108 M2：归属项目反推完成后、落库前判定；全局文档（无项目归属）不挂资源策略
        if (projectId != null) {
            requireIfContext("doc.write", ResourceTarget.project(projectId));
        }
        String content = resolveContent(req);
        if (content == null || content.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文档内容必填");
        }

        DocumentEntity e = new DocumentEntity();
        e.setKind(kind);
        e.setRequirementId(requirementId);
        e.setWorkItemId(blankToNull(req.workItemId()));
        e.setProjectId(projectId);
        e.setTitle(req.title().strip());
        e.setCurrentVersion(1);
        e.setStatus("draft");
        e.setTags(joinTagsChecked(req.tags()));
        e.setCreatedBy(actor());
        Instant now = Instant.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        e = docRepo.save(e);

        saveVersionRow(e, 1, content, "创建");

        log.info("文档已创建: id={} kind={} title={}", e.getId(), kind, e.getTitle());
        return get(e.getId(), 1);
    }

    @Transactional
    public DocDetail saveVersion(Long id, SaveVersionRequest req) {
        DocumentEntity e = requireDoc(id);
        requireDocWrite(e);
        String content = req.contentMd();
        if (content == null || content.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "内容必填");
        }
        boolean frozen = "frozen".equals(e.getStatus());
        if (frozen && (req.changeNote() == null || req.changeNote().isBlank())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文档已冻结，保存必须填写变更说明（FR-04）");
        }
        int newVer = e.getCurrentVersion() + 1;
        String note = req.changeNote() == null ? "" : req.changeNote().strip();
        saveVersionRow(e, newVer, content, note);
        e.setCurrentVersion(newVer);
        e.setUpdatedAt(Instant.now());
        docRepo.save(e);
        return get(e.getId(), newVer);
    }

    /**
     * 元数据更新（FR-08）：title/tags 部分更新（null=不修改，tags 空列表=清空）。
     * 不产生新版本、不受 frozen 限制（冻结只管正文基线），仅刷 updatedAt。
     */
    @Transactional
    public DocDetail update(Long id, DocUpdateRequest req) {
        DocumentEntity e = requireDoc(id);
        requireDocWrite(e);
        boolean changed = false;
        if (req.title() != null) {
            if (req.title().isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "文档标题不可为空白");
            }
            e.setTitle(req.title().strip());
            changed = true;
        }
        if (req.kind() != null) {
            if (!KINDS.contains(req.kind())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "kind 必须是 requirement/design/analysis/api-suite/report");
            }
            e.setKind(req.kind());
            changed = true;
        }
        if (req.tags() != null) {
            e.setTags(joinTagsChecked(req.tags()));
            changed = true;
        }
        if (!changed) {
            return get(id, null); // 幂等空更新：不刷 updatedAt
        }
        e.setUpdatedAt(Instant.now());
        docRepo.save(e);
        log.info("文档元数据已更新: id={} kind={} title={} tags={}", id, e.getKind(), e.getTitle(), e.getTags());
        return get(id, null);
    }

    /** joinTags + 长度护栏：tags 列 VARCHAR(500)，留 20 字符余量。 */
    private String joinTagsChecked(List<String> tags) {
        String joined = DocViews.joinTags(tags);
        if (joined.length() > 480) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "标签总长超限（拼接后 >480 字符）");
        }
        return joined;
    }

    /** 回退到指定历史版本：内容回填并生成新版本（FR-02，保留历史）。 */
    @Transactional
    public DocDetail revert(Long id, int versionNo) {
        DocumentEntity e = requireDoc(id);
        requireDocWrite(e);
        DocumentVersionEntity target = verRepo.findByDocumentIdAndVersionNo(id, versionNo)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "版本不存在: v" + versionNo));
        if (target.getVersionNo() == e.getCurrentVersion()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "目标版本已是当前版本");
        }
        int newVer = e.getCurrentVersion() + 1;
        String note = "回退到 v" + versionNo;
        saveVersionRow(e, newVer, target.getContentMd(), note);
        e.setCurrentVersion(newVer);
        e.setUpdatedAt(Instant.now());
        docRepo.save(e);
        return get(e.getId(), newVer);
    }

    // ---------------- 状态机（FR-04） ----------------

    @Transactional
    public DocDetail transition(Long id, String action) {
        DocumentEntity e = requireDoc(id);
        requireDocWrite(e);
        if (!ACTIONS.contains(action)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "action 必须是 submit/freeze/unfreeze");
        }
        String from = e.getStatus();
        switch (action) {
            case "submit" -> requireStatus(e, "draft", "仅 draft 可提交确认");
            case "freeze" -> requireStatus(e, "pending_confirm", "仅 pending_confirm 可冻结");
            case "unfreeze" -> requireStatus(e, "frozen", "仅 frozen 可解除冻结");
        }
        e.setStatus(action.equals("submit") ? "pending_confirm"
                : action.equals("freeze") ? "frozen" : "draft");
        e.setUpdatedAt(Instant.now());
        docRepo.save(e);
        log.info("文档状态流转: id={} {} -> {}", id, from, e.getStatus());
        return get(id, null);
    }

    // ---------------- diff / 检索 / 删除 ----------------

    public DiffView diff(Long id, int versionNo) {
        DocumentEntity e = requireDoc(id);
        requireDocRead(e);
        DocumentVersionEntity current = requireLatest(id);
        DocumentVersionEntity target = verRepo.findByDocumentIdAndVersionNo(id, versionNo)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "版本不存在: v" + versionNo));
        return TextDiff.diff(target.getContentMd(), current.getContentMd());
    }

    /** 全文检索（FR-06）：标题/内容/标签，跨当前版本正文。 */
    public List<DocView> search(String q) {
        if (q == null || q.isBlank()) {
            return List.of();
        }
        String kw = q.strip().toLowerCase();
        Set<String> scope = readableScope(); // CAP-108 M2：与 list 同口径过滤
        List<DocView> out = new ArrayList<>();
        for (DocumentEntity e : docRepo.findAll()) {
            if (scope != null && e.getProjectId() != null && !scope.contains(e.getProjectId())) {
                continue;
            }
            String title = e.getTitle() == null ? "" : e.getTitle();
            String tags = e.getTags() == null ? "" : e.getTags();
            String content = requireLatestOrNull(e.getId());
            boolean hit = title.toLowerCase().contains(kw)
                    || tags.toLowerCase().contains(kw)
                    || (content != null && content.toLowerCase().contains(kw));
            if (hit) {
                out.add(DocViews.doc(e));
            }
        }
        out.sort((a, b) -> b.updatedAt().compareTo(a.updatedAt()));
        return out;
    }

    @Transactional
    public void delete(Long id) {
        DocumentEntity e = requireDoc(id);
        requireDocWrite(e);
        verRepo.deleteByDocumentId(id);
        docRepo.delete(e);
        log.info("文档已删除: id={} title={}", id, e.getTitle());
    }

    public List<TemplateView> templates() {
        return DocTemplates.all();
    }

    // ---------------- 内部 ----------------

    private String resolveContent(DocRequest req) {
        if (req.template() != null && !req.template().isBlank()) {
            TemplateView t = DocTemplates.byKind(req.template());
            if (t != null) {
                return t.content();
            }
        }
        return req.contentMd();
    }

    private void saveVersionRow(DocumentEntity e, int verNo, String content, String note) {
        DocumentVersionEntity v = new DocumentVersionEntity();
        v.setDocumentId(e.getId());
        v.setVersionNo(verNo);
        v.setContentMd(content);
        v.setChangeNote(note == null ? "" : note);
        v.setCreatedBy(actor());
        v.setCreatedAt(Instant.now());
        verRepo.save(v);
    }

    private DocumentEntity requireDoc(Long id) {
        return docRepo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "文档不存在: " + id));
    }

    private DocumentVersionEntity requireLatest(Long id) {
        return verRepo.findTopByDocumentIdOrderByVersionNoDesc(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.INTERNAL, "文档无任何版本: " + id));
    }

    private String requireLatestOrNull(Long id) {
        return verRepo.findTopByDocumentIdOrderByVersionNoDesc(id)
                .map(DocumentVersionEntity::getContentMd).orElse(null);
    }

    private void requireStatus(DocumentEntity e, String expected, String msg) {
        if (!expected.equals(e.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, msg + "（当前 " + e.getStatus() + "）");
        }
    }

    private String actor() {
        return props.getAuthor() == null || props.getAuthor().isBlank() ? identityService.currentActor() : props.getAuthor();
    }

    /** CAP-108 M2 软边界：有上下文 → require；无上下文（内部异步/机器人）→ 跳过。 */
    private void requireIfContext(String operationId, ResourceTarget target) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require(operationId, target);
        }
    }

    /** 实例级读判定：按文档真实归属项目；全局文档（无项目归属）不挂资源策略，沿用现状。 */
    private void requireDocRead(DocumentEntity e) {
        if (e.getProjectId() != null) {
            requireIfContext("doc.read",
                    ResourceTarget.inProject("DOCUMENT", String.valueOf(e.getId()), e.getProjectId()));
        }
    }

    /** 实例级写判定：同 {@link #requireDocRead} 口径，挂 doc.write。 */
    private void requireDocWrite(DocumentEntity e) {
        if (e.getProjectId() != null) {
            requireIfContext("doc.write",
                    ResourceTarget.inProject("DOCUMENT", String.valueOf(e.getId()), e.getProjectId()));
        }
    }

    /** 列表/检索的可读项目范围：无上下文（或测试无 queryScope）→ null 不过滤；有上下文 → 可读集合（可空集）。 */
    private Set<String> readableScope() {
        return queryScope == null ? null : queryScope.readableProjectIdsForCurrent();
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.strip();
    }
}
