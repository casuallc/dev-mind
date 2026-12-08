package com.devmind.project;

import com.devmind.auth.IdentityService;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.project.dto.JiraManagedFields;
import com.devmind.common.dto.PageView;
import com.devmind.project.dto.RequirementRequest;
import com.devmind.project.dto.RequirementView;
import com.devmind.project.event.RequirementDeletedEvent;
import com.devmind.project.event.RequirementTerminalEvent;
import com.devmind.project.model.EnvironmentEntity;
import com.devmind.project.model.RequirementEntity;
import com.devmind.project.model.WorkItemEntity;
import com.devmind.project.repo.DesignRepository;
import com.devmind.project.repo.EnvironmentRepository;
import com.devmind.project.repo.ProjectRepository;
import com.devmind.project.repo.RelationRepository;
import com.devmind.project.repo.RequirementRepository;
import com.devmind.project.repo.WorkItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;

/**
 * Requirement（CAP-13 研发主线）：业务目标，主线关系的根。只做"身份 + 状态 + 关联"。
 * 状态派生聚合为主（recomputeStatus），仅 ACCEPTANCE→DONE（人工验收）与 CANCELLED 人工翻转，
 * rollup 不覆盖这两个人工终态。
 * 来源（source）：LOCAL 自建 / JIRA 同步。JIRA 来源的托管字段（title/description/type/priority/
 * assignee/reporter/labels/fixVersions/dueDate/externalKey）本地只读——公共 update 静默忽略，
 * 仅同步通道 createFromJira/syncFromJira 可写；本地字段 status/docId 同步绝不动，
 * ownerId 仅在为空时由同步回填（Jira 经办人映射到平台账号，CAP-19 FR-10），已有人工指派绝不覆盖。
 */
@Service
public class RequirementService {

    private static final Logger log = LoggerFactory.getLogger(RequirementService.class);

    private static final Set<String> STATUSES = Set.of(
            RequirementEntity.STATUS_DRAFT,
            RequirementEntity.STATUS_ANALYZING,
            RequirementEntity.STATUS_DESIGNING,
            RequirementEntity.STATUS_IN_PROGRESS,
            RequirementEntity.STATUS_ACCEPTANCE,
            RequirementEntity.STATUS_DONE,
            RequirementEntity.STATUS_CANCELLED);

    private static final Set<String> TYPES = Set.of(
            RequirementEntity.TYPE_FEATURE,
            RequirementEntity.TYPE_BUG,
            RequirementEntity.TYPE_IMPROVEMENT,
            RequirementEntity.TYPE_TASK);

    private static final Set<String> SOURCES = Set.of(
            RequirementEntity.SOURCE_LOCAL,
            RequirementEntity.SOURCE_JIRA);

    private final IdentityService identityService;
    private final ProjectRepository projectRepo;
    private final RequirementRepository requirementRepo;
    private final WorkItemRepository workItemRepo;
    private final DesignRepository designRepo;
    private final RelationRepository relationRepo;
    private final ObjectProvider<RequirementExternalRefLookup> externalRefLookup;
    private final ObjectProvider<RequirementAgentTimeLookup> agentTimeLookup;
    /** CAP-51 FR-06：需求删除事件（session 模块据此释放需求工作树） */
    private final DomainEventPublisher eventPublisher;
    /** CAP-73：验证环境绑定校验（同库 repo 直读，避免 service 间依赖） */
    private final EnvironmentRepository environmentRepo;
    /** CAP-108 M1：核心授权（create 硬校验；list/get 有上下文时软校验） */
    private final AuthorizationService authz;

    public RequirementService(ProjectRepository projectRepo,
                              RequirementRepository requirementRepo,
                              WorkItemRepository workItemRepo,
                              DesignRepository designRepo,
                              @Lazy RelationRepository relationRepo,
                              IdentityService identityService,
                              ObjectProvider<RequirementExternalRefLookup> externalRefLookup,
                              ObjectProvider<RequirementAgentTimeLookup> agentTimeLookup,
                              DomainEventPublisher eventPublisher,
                              EnvironmentRepository environmentRepo,
                              AuthorizationService authz) {
        this.identityService = identityService;
        this.projectRepo = projectRepo;
        this.requirementRepo = requirementRepo;
        this.workItemRepo = workItemRepo;
        this.designRepo = designRepo;
        this.relationRepo = relationRepo;
        this.externalRefLookup = externalRefLookup;
        this.agentTimeLookup = agentTimeLookup;
        this.eventPublisher = eventPublisher;
        this.environmentRepo = environmentRepo;
        this.authz = authz;
    }

    /** CAP-108 M1 软读边界：有可信上下文 → require(requirement.read)；无上下文（内部异步/机器人）保持原样。 */
    private void requireReadIfContext(String projectId) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require("requirement.read", ResourceTarget.project(projectId));
        }
    }

    /**
     * 需求分页列表：status/type/source 可组合过滤（空=不限），keyword 匹配 title/externalKey。
     * 排序：sortBy 白名单 seq（默认）/updatedAt，sortDir asc/desc（默认 desc）；按更新时间排序时
     * 追加 seq 倒序做稳定次序（同秒更新不分先后会翻页抖动）。
     * status 支持伪值 OPEN = 未完结（排除 DONE/CANCELLED），为前端列表默认视图。
     * page 从 0 起，size 限制 [1, 200] 防全量拉取打爆内存（Jira 首轮可同步数百上千条 DRAFT）。
     */
    public PageView<RequirementView> list(String projectId, String status, String type, String source,
                                          String keyword, String sortBy, String sortDir, int page, int size) {
        requireReadIfContext(projectId);
        requireProject(projectId);
        boolean openOnly = "OPEN".equalsIgnoreCase(status == null ? "" : status.trim());
        String st = (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status) || openOnly)
                ? null : normalizeStatus(status);
        String tp = (type == null || type.isBlank() || "ALL".equalsIgnoreCase(type))
                ? null : normalizeType(type);
        String src = (source == null || source.isBlank() || "ALL".equalsIgnoreCase(source))
                ? null : normalizeSource(source);
        String kw = (keyword == null || keyword.isBlank()) ? null : keyword.trim();
        int p = Math.max(0, page);
        int s = Math.min(Math.max(1, size), 200);
        Sort.Direction dir = "asc".equalsIgnoreCase(sortDir) ? Sort.Direction.ASC : Sort.Direction.DESC;
        String field = "updatedAt".equals(sortBy) ? "updatedAt" : "seq";
        Sort sort = Sort.by(dir, field);
        if (!"seq".equals(field)) sort = sort.and(Sort.by(Sort.Direction.DESC, "seq"));
        PageRequest pageable = PageRequest.of(p, s, sort);
        Page<RequirementEntity> result = requirementRepo.search(projectId, st, tp, src, kw, openOnly, pageable);
        List<String> ids = result.getContent().stream().map(RequirementEntity::getId).toList();
        Map<String, RequirementExternalRefLookup.ExternalRef> refs = refsFor(ids);
        Map<String, Long> agentSeconds = agentSecondsFor(ids);
        return new PageView<>(result.getContent().stream()
                .map(e -> toView(e, refs.get(e.getId()), agentSeconds.get(e.getId()))).toList(),
                result.getTotalElements(), p, s);
    }

    public RequirementView get(String projectId, String requirementId) {
        requireReadIfContext(projectId);
        RequirementEntity e = requireEntity(projectId, requirementId);
        return toView(e, refsFor(List.of(e.getId())).get(e.getId()),
                agentSecondsFor(List.of(e.getId())).get(e.getId()));
    }

    /** 创建需求（API 通道，source=LOCAL）：DRAFT 起步，seq 项目内自增（(project_id, seq) 唯一约束兜底）。
     *  CAP-108 M1 硬边界：无认证上下文 → 401，内部自动链路调用方须以系统任务身份建立上下文。 */
    public synchronized RequirementView create(String projectId, RequirementRequest req) {
        authz.require("requirement.create", ResourceTarget.project(projectId));
        requireProject(projectId);
        RequirementEntity e = newRequirement(projectId);
        e.setTitle(req.title().trim());
        e.setDescription(MainlineSupport.blankToNull(req.description()));
        e.setType(req.type() == null || req.type().isBlank()
                ? RequirementEntity.TYPE_FEATURE : normalizeType(req.type()));
        e.setOwnerId(MainlineSupport.blankToNull(req.ownerId()));
        e.setDocId(req.docId());
        e.setSource(RequirementEntity.SOURCE_LOCAL);
        applyExtensionFields(e, req.priority(), req.assignee(), req.reporter(),
                req.labels(), req.fixVersions(), parseDueDate(req.dueDate()));
        if (req.verifyEnvironmentId() != null && req.verifyEnvironmentId() > 0) {
            applyVerifyEnvironment(e, req.verifyEnvironmentId());
        }
        requirementRepo.save(e);
        log.info("需求已创建: projectId={} code={} title={}", projectId, code(e.getSeq()), e.getTitle());
        return toView(e, null, null);
    }

    /**
     * 公共更新：JIRA 来源的托管字段本地只读（静默忽略，防老客户端全量 PUT 报错），
     * 仅本地字段 ownerId/docId 对全部来源放行。
     */
    public RequirementView update(String projectId, String requirementId, RequirementRequest req) {
        RequirementEntity e = requireEntity(projectId, requirementId);
        if (RequirementEntity.SOURCE_JIRA.equals(e.getSource())) {
            log.info("Jira 来源需求托管字段本地只读，忽略变更: {} {}", code(e.getSeq()), e.getExternalKey());
        } else {
            if (req.title() != null && !req.title().isBlank()) e.setTitle(req.title().trim());
            if (req.description() != null) e.setDescription(MainlineSupport.blankToNull(req.description()));
            if (req.type() != null && !req.type().isBlank()) e.setType(normalizeType(req.type()));
            if (req.priority() != null) e.setPriority(MainlineSupport.blankToNull(req.priority()));
            if (req.assignee() != null) e.setAssignee(MainlineSupport.blankToNull(req.assignee()));
            if (req.reporter() != null) e.setReporter(MainlineSupport.blankToNull(req.reporter()));
            if (req.labels() != null) e.setLabels(joinCsv(req.labels(), 512));
            if (req.fixVersions() != null) e.setFixVersions(joinCsv(req.fixVersions(), 256));
            if (req.dueDate() != null) {
                e.setDueDate(req.dueDate().isBlank() ? null : parseDueDate(req.dueDate()));
            }
        }
        if (req.ownerId() != null) e.setOwnerId(MainlineSupport.blankToNull(req.ownerId()));
        if (req.docId() != null) e.setDocId(req.docId());
        // CAP-73：验证环境绑定（null=不变，0=解除绑定；本地字段对全部来源放行）
        if (req.verifyEnvironmentId() != null) {
            if (req.verifyEnvironmentId() <= 0) {
                e.setVerifyEnvironmentId(null);
            } else {
                applyVerifyEnvironment(e, req.verifyEnvironmentId());
            }
        }
        e.setUpdatedAt(Instant.now());
        return toView(requirementRepo.save(e),
                refsFor(List.of(e.getId())).get(e.getId()),
                agentSecondsFor(List.of(e.getId())).get(e.getId()));
    }

    /** Jira 同步专用创建：source=JIRA，托管字段全部落列（标题/描述为 Jira 原文，无前缀无尾注）；
     *  创建/更新时间取 issue 自身的 created/updated（缺省回退当前时刻）。
     *  ownerId 为 Jira 经办人映射到的平台用户（CAP-19 FR-10，映射不到传 null 保持空）。 */
    public synchronized RequirementView createFromJira(String projectId, JiraManagedFields f, String ownerId) {
        requireProject(projectId);
        RequirementEntity e = newRequirement(projectId);
        e.setSource(RequirementEntity.SOURCE_JIRA);
        applyJiraFields(e, f);
        if (ownerId != null && !ownerId.isBlank()) {
            e.setOwnerId(ownerId);
        }
        if (f.issueCreated() != null) e.setCreatedAt(f.issueCreated());
        e.setUpdatedAt(f.issueUpdated() != null ? f.issueUpdated() : e.getCreatedAt());
        requirementRepo.save(e);
        log.info("需求已由 Jira 导入: projectId={} code={} key={} owner={}", projectId, code(e.getSeq()),
                f.externalKey(), ownerId);
        return toView(e, null, null);
    }

    /**
     * Jira 同步专用更新：无条件刷新托管字段（本地只读不会冲突），
     * 更新时间取 issue 自身的 updated；本地字段 status/docId 不动，
     * ownerId 仅在当前为空且本次映射到平台用户时回填（已有人工指派绝不覆盖，CAP-19 FR-10）。
     */
    public RequirementView syncFromJira(String projectId, String requirementId, JiraManagedFields f,
                                        String ownerId) {
        RequirementEntity e = requireEntity(projectId, requirementId);
        e.setSource(RequirementEntity.SOURCE_JIRA);
        applyJiraFields(e, f);
        if (ownerId != null && !ownerId.isBlank()
                && (e.getOwnerId() == null || e.getOwnerId().isBlank())) {
            e.setOwnerId(ownerId);
        }
        e.setUpdatedAt(f.issueUpdated() != null ? f.issueUpdated() : Instant.now());
        return toView(requirementRepo.save(e), null, null);
    }

    /**
     * CAP-47 FR-04 推送后转 Jira 托管：**只**置 source + externalKey（+ updatedAt）。
     * 刻意不套用托管字段——推送参数不含 fixVersions/reporter，立即套用会拿 Jira 空值把本地已填值清空；
     * 托管字段的收敛交给同步覆盖或「从 Jira 刷新」。本地 status/ownerId/docId 不动。
     */
    public void markPushedToJira(String projectId, String requirementId, String externalKey) {
        RequirementEntity e = requireEntity(projectId, requirementId);
        e.setSource(RequirementEntity.SOURCE_JIRA);
        e.setExternalKey(externalKey);
        e.setUpdatedAt(Instant.now());
        requirementRepo.save(e);
        log.info("需求已转 Jira 托管: {} {} key={}", code(e.getSeq()), requirementId, externalKey);
    }

    private RequirementEntity newRequirement(String projectId) {
        RequirementEntity e = new RequirementEntity();
        e.setId(MainlineSupport.shortId());
        e.setProjectId(projectId);
        Long max = requirementRepo.findMaxSeqByProjectId(projectId);
        e.setSeq(max == null ? 1 : max + 1);
        e.setStatus(RequirementEntity.STATUS_DRAFT);
        e.setCreatedBy(identityService.currentActor());
        Instant now = Instant.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        return e;
    }

    /** 托管字段落列（同步通道），title 截 240 防溢出。 */
    private void applyJiraFields(RequirementEntity e, JiraManagedFields f) {
        String title = f.title() == null ? "" : f.title().trim();
        e.setTitle(title.length() > 240 ? title.substring(0, 240) : title);
        e.setDescription(MainlineSupport.blankToNull(f.description()));
        e.setType(f.type() == null || f.type().isBlank()
                ? RequirementEntity.TYPE_FEATURE : normalizeType(f.type()));
        e.setExternalKey(MainlineSupport.blankToNull(f.externalKey()));
        e.setEstimatedSeconds(f.estimatedSeconds());
        e.setSpentSeconds(f.spentSeconds());
        applyExtensionFields(e, f.priority(), f.assignee(), f.reporter(),
                f.labels(), f.fixVersions(), f.dueDate());
    }

    /** 扩展字段落列（Jira 同步与本地自建共用）。 */
    private void applyExtensionFields(RequirementEntity e, String priority, String assignee, String reporter,
                                      List<String> labels, List<String> fixVersions, LocalDate dueDate) {
        e.setPriority(MainlineSupport.blankToNull(priority));
        e.setAssignee(MainlineSupport.blankToNull(assignee));
        e.setReporter(MainlineSupport.blankToNull(reporter));
        e.setLabels(joinCsv(labels, 512));
        e.setFixVersions(joinCsv(fixVersions, 256));
        e.setDueDate(dueDate);
    }

    private static String joinCsv(List<String> items, int maxLen) {
        if (items == null || items.isEmpty()) return null;
        String csv = String.join(",", items.stream()
                .filter(x -> x != null && !x.isBlank())
                .map(String::trim)
                .toList());
        if (csv.isEmpty()) return null;
        return csv.length() > maxLen ? csv.substring(0, maxLen) : csv;
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return List.of(csv.split(","));
    }

    private LocalDate parseDueDate(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return LocalDate.parse(s.trim());
        } catch (Exception ex) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "非法截止日期: " + s + "（格式 yyyy-MM-dd）");
        }
    }

    /** 人工状态翻转（验收 DONE / 取消 CANCELLED 等）；只校验状态值合法，不限制转换路径。 */
    public RequirementView updateStatus(String projectId, String requirementId, String status) {
        return updateStatus(projectId, requirementId, status, null);
    }

    /**
     * 人工状态翻转（带 force）。DONE 前置检查：存在未完结工作单元时拒绝（409），
     * 防止 WI 还在跑需求却先完结（rollup 又会把它顶回 IN_PROGRESS，状态打架）；force=true 强制完成。
     */
    public RequirementView updateStatus(String projectId, String requirementId, String status, Boolean force) {
        RequirementEntity e = requireEntity(projectId, requirementId);
        String next = normalizeStatus(status);
        String prev = e.getStatus();
        if (RequirementEntity.STATUS_DONE.equals(next) && !Boolean.TRUE.equals(force)) {
            long active = workItemRepo.findByRequirementIdOrderBySeqAsc(requirementId).stream()
                    .filter(w -> !isTerminal(w.getStatus()))
                    .count();
            if (active > 0) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "存在 " + active + " 个未完结工作单元，不能直接 DONE；请先完结工作单元，或确认强制完成");
            }
        }
        e.setStatus(next);
        e.setUpdatedAt(Instant.now());
        RequirementView view = toView(requirementRepo.save(e), refsFor(List.of(e.getId())).get(e.getId()),
                agentSecondsFor(List.of(e.getId())).get(e.getId()));
        // CAP-51 FR-06：进终态 → 释放需求工作树并删远端需求分支（事件带 workspaceOwner：
        // owner 冻结在 workspace_owner 列，监听方不再反查需求行）。清理失败不阻断翻转。
        if (RequirementEntity.STATUS_DONE.equals(next) || RequirementEntity.STATUS_CANCELLED.equals(next)) {
            eventPublisher.publish(new RequirementTerminalEvent(requirementId, projectId,
                    e.getWorkspaceOwner(), next, identityService.currentActor()));
        }
        log.info("需求状态推进: {} {} -> {}", code(e.getSeq()), prev, next);
        return view;
    }

    /** CAP-38 FR-01：流程阶段跳过标记落库（flow 模块用；仅保存实体并刷新 updatedAt）。 */
    public void saveStageFlags(RequirementEntity e) {
        e.setUpdatedAt(Instant.now());
        requirementRepo.save(e);
    }

    /** 删除需求：级联清理其 Work Item / Design / 相关 Relation。派生 deleteBy 查询需事务上下文。 */
    @org.springframework.transaction.annotation.Transactional
    public void delete(String projectId, String requirementId) {
        RequirementEntity e = requireEntity(projectId, requirementId);
        workItemRepo.deleteByRequirementId(requirementId);
        designRepo.deleteByRequirementId(requirementId);
        relationRepo.deleteByFromTypeAndFromId("requirement", requirementId);
        relationRepo.deleteByToTypeAndToId("requirement", requirementId);
        requirementRepo.delete(e);
        // CAP-51 FR-06：需求删除 → 释放节点上的需求工作树（丢弃语义）。事件带 workspaceOwner：
        // 需求行随即删除，监听方再查不到归属用户（owner 冻结在 workspace_owner 列上）。
        eventPublisher.publish(new RequirementDeletedEvent(requirementId, projectId,
                e.getWorkspaceOwner(), identityService.currentActor()));
        log.info("需求已删除: projectId={} code={}", projectId, code(e.getSeq()));
    }

    /**
     * CAP-51 FR-09：需求工作区转为占用中（OPEN）。owner 只在首次建工作区时冻结写入，
     * 之后不随需求负责人漂移（runner 目录已按该用户名分桶，改了会指向另一块地）。
     */
    public void markWorkspaceOpen(String requirementId, String workspaceOwner) {
        requirementRepo.findById(requirementId).ifPresent(e -> {
            boolean dirty = false;
            if (e.getWorkspaceOwner() == null || e.getWorkspaceOwner().isBlank()) {
                e.setWorkspaceOwner(workspaceOwner);
                dirty = true;
            }
            if (!RequirementEntity.WORKSPACE_OPEN.equals(e.getWorkspaceState())) {
                e.setWorkspaceState(RequirementEntity.WORKSPACE_OPEN);
                dirty = true;
            }
            if (dirty) {
                e.setUpdatedAt(Instant.now());
                requirementRepo.save(e);
            }
        });
    }

    /** CAP-51 FR-04：需求工作区已收口（FINALIZED）。工作树仍保留在节点上（后续会话接着用）。 */
    public void markWorkspaceFinalized(String requirementId) {
        requirementRepo.findById(requirementId).ifPresent(e -> {
            if (RequirementEntity.WORKSPACE_FINALIZED.equals(e.getWorkspaceState())) {
                return;
            }
            e.setWorkspaceState(RequirementEntity.WORKSPACE_FINALIZED);
            e.setUpdatedAt(Instant.now());
            requirementRepo.save(e);
        });
    }

    /**
     * 需求工作区被手动清理（释放，丢弃语义）：状态回到「未开启」（null = 初始口径）——
     * 工作区在节点上已不存在，后续再开会话会重建。与 markWorkspaceOpen 的自然衔接：
     * 下次 launch 会重新置 OPEN。
     */
    public void markWorkspaceReleased(String requirementId) {
        requirementRepo.findById(requirementId).ifPresent(e -> {
            if (e.getWorkspaceState() == null || e.getWorkspaceState().isBlank()) {
                return;
            }
            e.setWorkspaceState(null);
            e.setUpdatedAt(Instant.now());
            requirementRepo.save(e);
        });
    }

    /**
     * 派生状态重算（rollup）：Work Item 状态变化后调用。
     * 人工终态 CANCELLED 不覆盖；DONE 在工作单元重新活跃时回滚（→ DESIGNING/IN_PROGRESS），
     * 全终态时保持 DONE 不回退 ACCEPTANCE；无 Work Item 时保持现值（DRAFT/ANALYZING 由人工或分析会话推进）。
     */
    public void recomputeStatus(String requirementId) {
        RequirementEntity e = requireById(requirementId);
        if (RequirementEntity.STATUS_CANCELLED.equals(e.getStatus())) {
            return;
        }
        List<WorkItemEntity> items = workItemRepo.findByRequirementIdOrderBySeqAsc(requirementId);
        if (items.isEmpty()) {
            return;
        }
        String next;
        boolean designing = items.stream().anyMatch(w -> WorkItemEntity.TYPE_DESIGN.equals(w.getType())
                && !isTerminal(w.getStatus()));
        boolean active = items.stream().anyMatch(w -> !isTerminal(w.getStatus()));
        if (RequirementEntity.STATUS_DONE.equals(e.getStatus()) && !designing && !active) {
            // 人工 DONE 且工作单元全终态：保持 DONE（不回退 ACCEPTANCE）
            return;
        }
        if (designing) {
            next = RequirementEntity.STATUS_DESIGNING;
        } else if (active) {
            next = RequirementEntity.STATUS_IN_PROGRESS;
        } else {
            next = RequirementEntity.STATUS_ACCEPTANCE;
        }
        if (!next.equals(e.getStatus())) {
            String prev = e.getStatus();
            e.setStatus(next);
            e.setUpdatedAt(Instant.now());
            requirementRepo.save(e);
            log.info("需求状态 rollup: {} {} -> {}", code(e.getSeq()), prev, next);
        }
    }

    private boolean isTerminal(String status) {
        return WorkItemEntity.STATUS_DONE.equals(status) || WorkItemEntity.STATUS_CANCELLED.equals(status);
    }

    /** 供其他模块按 id 校验需求归属（关联字段写入前校验）。 */
    public RequirementEntity requireEntity(String projectId, String requirementId) {
        return requirementRepo.findById(requirementId)
                .filter(x -> x.getProjectId().equals(projectId))
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "需求不存在: " + requirementId));
    }

    /** 按 id 直查（不要求项目上下文），供会话等用 requirementId 反推 projectId。 */
    public RequirementEntity requireById(String requirementId) {
        return requirementRepo.findById(requirementId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "需求不存在: " + requirementId));
    }

    /** 按项目 + 序号直查（发版归集从 commit message 解析 REQ-<seq> 后定位用；找不到返回空）。 */
    public java.util.Optional<RequirementEntity> findByProjectSeq(String projectId, long seq) {
        return requirementRepo.findByProjectIdAndSeq(projectId, seq);
    }

    /**
     * CAP-76：工具/机器人入口的统一需求寻址——内部 id、展示编号 {@code REQ-<seq>}、纯数字 seq 三种写法都接受。
     * 先按 id 直查（id 为短字符串，不会与数字编号冲突），未命中再按项目内编号解析；
     * 编号解析需要项目上下文（缺省项目由调用方从会话绑定补齐）。找不到时抛 NOT_FOUND 并提示下一步。
     */
    public RequirementEntity resolveRef(String projectId, String requirementId, Long seq) {
        String ref = requirementId == null ? null : requirementId.trim();
        if (ref != null && !ref.isEmpty()) {
            var byId = requirementRepo.findById(ref);
            if (byId.isPresent()) {
                return byId.get();
            }
        }
        Long n = seq;
        if (n == null && ref != null) {
            Matcher m = SEQ_REF.matcher(ref);
            if (m.matches()) {
                try {
                    n = Long.parseLong(m.group(1));
                } catch (NumberFormatException ignored) {
                    n = null;
                }
            }
        }
        if (n != null) {
            if (projectId == null || projectId.isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "按需求编号 REQ-" + n + " 操作需要项目上下文，请提供 projectId 或先绑定项目");
            }
            long target = n;
            return findByProjectSeq(projectId, target)
                    .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                            "项目内不存在需求 REQ-" + target + "；请先调用 list_requirements 确认编号"));
        }
        throw new DevMindException(ErrorCode.NOT_FOUND,
                "需求不存在: " + (ref == null || ref.isEmpty() ? "(空)" : ref)
                        + "；请传内部 id 或项目内编号 REQ-<seq>（可先调用 list_requirements）");
    }

    private static final java.util.regex.Pattern SEQ_REF =
            java.util.regex.Pattern.compile("(?i)^(?:REQ-?)?(\\d+)$");

    private void requireProject(String projectId) {
        projectRepo.findById(projectId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "项目不存在: " + projectId));
    }

    private String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "需求状态不能为空");
        }
        String s = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(s)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "非法需求状态: " + status + "（可选 " + String.join("/", STATUSES) + "）");
        }
        return s;
    }

    private String normalizeType(String type) {
        String t = type.trim().toUpperCase(Locale.ROOT);
        if (!TYPES.contains(t)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "非法需求类型: " + type + "（可选 " + String.join("/", TYPES) + "）");
        }
        return t;
    }

    private String normalizeSource(String source) {
        String s = source.trim().toUpperCase(Locale.ROOT);
        if (!SOURCES.contains(s)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "非法需求来源: " + source + "（可选 " + String.join("/", SOURCES) + "）");
        }
        return s;
    }

    /** 批量反查外部引用（external_links），端口缺席（project 单独测试）时返回空 map。 */
    private Map<String, RequirementExternalRefLookup.ExternalRef> refsFor(List<String> ids) {
        RequirementExternalRefLookup lookup = externalRefLookup.getIfAvailable();
        if (lookup == null || ids.isEmpty()) {
            return Map.of();
        }
        return lookup.refsFor(ids);
    }

    /** 批量反查 AI 实际耗时（CAP-27，会话时长汇总），端口缺席（project 单独测试）时返回空 map。 */
    private Map<String, Long> agentSecondsFor(List<String> ids) {
        RequirementAgentTimeLookup lookup = agentTimeLookup.getIfAvailable();
        if (lookup == null || ids.isEmpty()) {
            return Map.of();
        }
        return lookup.secondsFor(ids);
    }

    private String code(Long seq) {
        return "REQ-" + seq;
    }

    /** CAP-73：绑定验证环境——必须同项目且非 PROD（红线：PROD 永远不可作为验证目标） */
    private void applyVerifyEnvironment(RequirementEntity e, Long envId) {
        EnvironmentEntity env = environmentRepo.findById(envId)
                .orElseThrow(() -> new DevMindException(ErrorCode.BAD_REQUEST, "验证环境不存在: " + envId));
        if (!e.getProjectId().equals(env.getProjectId())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "验证环境 " + envId + " 不属于本项目");
        }
        if (EnvironmentEntity.PROD.equals(env.getName())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "PROD 环境不可作为验证绑定目标");
        }
        e.setVerifyEnvironmentId(envId);
    }

    private RequirementView toView(RequirementEntity e, RequirementExternalRefLookup.ExternalRef ref,
                                   Long agentSeconds) {
        return new RequirementView(e.getId(), e.getProjectId(), e.getSeq(), code(e.getSeq()), e.getTitle(),
                e.getDescription(), e.getStatus(), e.getType(), e.getOwnerId(), e.getDocId(),
                e.getSource(), e.getPriority(), e.getAssignee(), e.getReporter(),
                splitCsv(e.getLabels()), splitCsv(e.getFixVersions()), e.getDueDate(),
                e.getExternalKey(), ref == null ? null : ref.externalUrl(),
                ref == null ? null : ref.remoteStatus(),
                agentSeconds, e.getEstimatedSeconds(), e.getSpentSeconds(),
                e.getCreatedBy(), e.getCreatedAt(), e.getUpdatedAt(),
                e.getAnalysisSkipped(), e.getDesignSkipped(), e.getVerifyEnvironmentId());
    }
}
