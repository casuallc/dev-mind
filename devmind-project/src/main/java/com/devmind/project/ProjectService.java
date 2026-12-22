package com.devmind.project;

import com.devmind.auth.IdentityService;
import com.devmind.auth.authz.SubjectResolver;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.project.authz.ProjectAccess;
import com.devmind.project.authz.ProjectQueryScope;
import com.devmind.project.config.ProjectProperties;
import com.devmind.project.config.WorktreeProperties;
import com.devmind.project.dto.BuildStepRequest;
import com.devmind.project.dto.BuildStepView;
import com.devmind.project.dto.ContextSummaryView;
import com.devmind.project.dto.LockRequest;
import com.devmind.project.dto.ProjectLockView;
import com.devmind.project.dto.ProjectRequest;
import com.devmind.project.dto.ProjectView;
import com.devmind.project.dto.ReleaseConfigRequest;
import com.devmind.project.dto.ReleaseConfigView;
import com.devmind.project.dto.RepoRequest;
import com.devmind.project.dto.RepoView;
import com.devmind.project.dto.WorktreeView;
import com.devmind.project.model.BuildStepEntity;
import com.devmind.project.model.GitRepositoryEntity;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.model.Project;
import com.devmind.project.model.ProjectLockEntity;
import com.devmind.project.model.ProjectMemberEntity;
import com.devmind.project.model.ProjectRepoEntity;
import com.devmind.project.model.ReleaseConfigEntity;
import com.devmind.project.repo.BuildStepRepository;
import com.devmind.project.repo.DesignRepository;
import com.devmind.project.repo.EnvironmentRepository;
import com.devmind.project.repo.ProjectLockRepository;
import com.devmind.project.repo.ProjectMemberRepository;
import com.devmind.project.repo.ProjectRepoRepository;
import com.devmind.project.repo.ProjectRepository;
import com.devmind.project.repo.RelationRepository;
import com.devmind.project.repo.ReleaseConfigRepository;
import com.devmind.project.repo.RequirementRepository;
import com.devmind.project.repo.WorkItemRepository;
import com.devmind.project.scan.RepoScanner;
import jakarta.annotation.PostConstruct;
import jakarta.transaction.Transactional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * CAP-02 项目管理：项目 CRUD（FR-01）、标签（FR-02）、构建配置（FR-04）、
 * 发版配置（FR-05）、API 文档源（FR-06）、上下文摘要（FR-07）、worktree 规范（FR-08）、
 * 项目锁定（FR-09）。CAP-36：服务器管理（原 FR-03）随 SSH/HTTP 通道下线，执行目标统一为 runner 节点。
 *
 * <p>同时保留 {@link #requireProject(String)} 供会话能力按 projectId 取项目（向后兼容 MVP）。</p>
 */
@Service
public class ProjectService {

    private static final Logger log = LoggerFactory.getLogger(ProjectService.class);
    private static final String STATUS_ACTIVE = "ACTIVE";
    private static final String STATUS_ARCHIVED = "ARCHIVED";

    private final IdentityService identityService;
    private final ProjectProperties props;
    private final WorktreeProperties worktreeProps;
    private final ProjectRepository projectRepo;
    private final ProjectRepoRepository repoRepo;
    private final BuildStepRepository stepRepo;
    private final ReleaseConfigRepository releaseRepo;
    private final ProjectLockRepository lockRepo;
    private final RequirementRepository requirementRepo;
    private final WorkItemRepository workItemRepo;
    private final DesignRepository designRepo;
    private final RelationRepository relationRepo;
    private final EnvironmentRepository environmentRepo;
    private final RepoScanner repoScanner;
    /** CAP-29：全局仓库登记（唯一数据源）；项目仓库只关联不复制 */
    private final GitRepoService gitRepoService;
    /** CAP-62/CAP-108：项目成员（可见性判定） */
    private final ProjectMemberRepository memberRepo;
    /** CAP-108 M1：核心授权（有可信上下文时在 Service 边界硬校验） */
    private final AuthorizationService authz;
    /** CAP-108 M1：列表查询范围（按可见性过滤） */
    private final ProjectQueryScope queryScope;
    /** CAP-62 FR-05：writable 视图标记的判定事实源（与 PROJECT_WRITE 策略同口径） */
    private final ProjectAccess projectAccess;
    /** CAP-62 FR-05：writable 判定的主体解析（与授权引擎同一入口） */
    private final SubjectResolver subjects;

    public ProjectService(IdentityService identityService,
                            ProjectProperties props,
                          WorktreeProperties worktreeProps,
                          ProjectRepository projectRepo,
                          ProjectRepoRepository repoRepo,
                          BuildStepRepository stepRepo,
                          ReleaseConfigRepository releaseRepo,
                          ProjectLockRepository lockRepo,
                          RequirementRepository requirementRepo,
                          WorkItemRepository workItemRepo,
                          DesignRepository designRepo,
                          RelationRepository relationRepo,
                          EnvironmentRepository environmentRepo,
                          RepoScanner repoScanner,
                          GitRepoService gitRepoService,
                          ProjectMemberRepository memberRepo,
                          AuthorizationService authz,
                          ProjectQueryScope queryScope,
                          ProjectAccess projectAccess,
                          SubjectResolver subjects) {
        this.identityService = identityService;
        this.props = props;
        this.worktreeProps = worktreeProps;
        this.projectRepo = projectRepo;
        this.repoRepo = repoRepo;
        this.stepRepo = stepRepo;
        this.releaseRepo = releaseRepo;
        this.lockRepo = lockRepo;
        this.requirementRepo = requirementRepo;
        this.workItemRepo = workItemRepo;
        this.designRepo = designRepo;
        this.relationRepo = relationRepo;
        this.environmentRepo = environmentRepo;
        this.repoScanner = repoScanner;
        this.gitRepoService = gitRepoService;
        this.memberRepo = memberRepo;
        this.authz = authz;
        this.queryScope = queryScope;
        this.projectAccess = projectAccess;
        this.subjects = subjects;
    }

    /** 启动种子：projects 表为空且配置了 default-path 时，把 yml 预置仓库注册为 id=default 的项目（MVP 平滑迁移）。 */
    @PostConstruct
    public void seedFromConfig() {
        if (projectRepo.count() == 0) {
            String path = props.getDefaultPath();
            if (path != null && !path.isBlank() && isGitRepo(Path.of(path))) {
                ProjectEntity e = new ProjectEntity();
                e.setId("default");
                e.setName(props.getDefaultName());
                e.setPath(Path.of(path).toAbsolutePath().normalize().toString());
                e.setDefaultBranch(worktreeProps.getBaseBranch());
                e.setTags(joinTags(props.getDefaultTags()));
                e.setStatus(STATUS_ACTIVE);
                e.setOwnerId(identityService.currentActor());
                e.setCreatedBy(identityService.currentActor());
                Instant now = Instant.now();
                e.setCreatedAt(now);
                e.setUpdatedAt(now);
                projectRepo.save(e);
                log.info("CAP-02 种子项目已注册: id=default name={} path={}", props.getDefaultName(), path);
            }
        }
        migrateProjectRepos();
        migrateVisibilityAndMembers();
    }

    /**
     * CAP-62 FR-06 存量迁移：WORKLOG 项目置 PRIVATE + 归属用户为唯一 OWNER 成员；
     * 其余项目可见性兜底 PUBLIC（getter 兜底，无需回写）、ownerId 空补 createdBy（再空落 local）、
     * 创建者补 OWNER 成员行（created_by 为空即 owner=local 的项目成员行留空，不登记 local）。
     */
    private void migrateVisibilityAndMembers() {
        for (ProjectEntity p : projectRepo.findAll()) {
            boolean dirty = false;
            boolean worklog = ProjectEntity.KIND_WORKLOG.equals(p.getKind());
            if (worklog && !ProjectEntity.VISIBILITY_PRIVATE.equals(p.getVisibility())) {
                p.setVisibility(ProjectEntity.VISIBILITY_PRIVATE);
                dirty = true;
            }
            if (p.getOwnerId() == null || p.getOwnerId().isBlank()) {
                p.setOwnerId(p.getCreatedBy() != null && !p.getCreatedBy().isBlank()
                        ? p.getCreatedBy() : "local");
                dirty = true;
            }
            String ownerCandidate = worklog ? p.getOwnerId() : p.getCreatedBy();
            ensureMember(p.getId(), ownerCandidate, ProjectMemberEntity.ROLE_OWNER, "system-migration");
            if (dirty) {
                p.setUpdatedAt(Instant.now());
                projectRepo.save(p);
                log.info("CAP-62 项目可见性迁移: id={} visibility={} owner={}", p.getId(), p.getVisibility(), p.getOwnerId());
            }
        }
    }

    /** 幂等补成员行；"local" 等非真实用户主体不登记（CAP-62 FR-06：无创建者项目成员行留空）。 */
    private void ensureMember(String projectId, String username, String role, String createdBy) {
        if (memberRepo == null || username == null || username.isBlank() || "local".equals(username)) {
            return;
        }
        if (memberRepo.existsByProjectIdAndUserId(projectId, username)) {
            return;
        }
        ProjectMemberEntity m = new ProjectMemberEntity();
        m.setProjectId(projectId);
        m.setUserId(username);
        m.setProjectRole(role);
        m.setCreatedAt(Instant.now());
        m.setCreatedBy(createdBy);
        memberRepo.save(m);
    }

    /**
     * P0-4 多库模型迁移：projects.path → project_repos 主库记录。
     * 对每个尚无仓库记录的项目补一条 is_primary=1 的 CODE 库；projects.path 此后作为主库镜像列维护。
     */
    private void migrateProjectRepos() {
        for (ProjectEntity p : projectRepo.findAll()) {
            // CAP-41：WORKLOG 项目无仓库语义（path 是 worklog:// 逻辑占位），不补仓库行
            if (ProjectEntity.KIND_WORKLOG.equals(p.getKind())) {
                continue;
            }
            if (p.getPath() == null || p.getPath().isBlank() || repoRepo.countByProjectId(p.getId()) > 0) {
                continue;
            }
            ProjectRepoEntity r = new ProjectRepoEntity();
            r.setProjectId(p.getId());
            r.setName(repoDirName(p.getPath()));
            r.setPath(p.getPath());
            r.setDefaultBranch(p.getDefaultBranch());
            r.setRole(ProjectRepoEntity.ROLE_CODE);
            r.setIsPrimary(true);
            r.setSortOrder(0);
            Instant now = Instant.now();
            r.setCreatedAt(now);
            r.setUpdatedAt(now);
            repoRepo.save(r);
            log.info("P0-4 项目仓库已迁移: projectId={} primary={}", p.getId(), p.getPath());
        }
    }

    // ---------------- 项目 CRUD ----------------

    /**
     * 项目列表。kind 过滤：null/空白 = 排除 WORKLOG 空间（工作日志是会话调度载体，不进项目列表/切换语义）；
     * "ALL" = 不过滤（后台管理、currentId 校验用）；其余值按种类精确匹配。
     * CAP-108 M1：存在可信执行上下文时按可见性过滤（软边界——无上下文的内部异步调用保持原样，M2 迁移）。
     */
    public List<ProjectView> list(String status, String kind) {
        return filterAndMap(fetchEntities(status, null), kind);
    }

    /**
     * CAP-109 FR-01：带关键字的列表。keyword 下推 DB（name/description/path 小写 like），
     * kind 过滤与可读范围过滤沿用内存逻辑；保持全量 List 返回，不引入分页。
     */
    public List<ProjectView> list(String status, String kind, String keyword) {
        return filterAndMap(fetchEntities(status, keyword), kind);
    }

    private List<ProjectEntity> fetchEntities(String status, String keyword) {
        String st = (status == null || status.isBlank() || "ALL".equalsIgnoreCase(status))
                ? null : status.toUpperCase();
        String kw = (keyword == null || keyword.isBlank()) ? null : keyword.trim();
        if (kw == null) {
            return st == null ? projectRepo.findAllByOrderByCreatedAtDesc()
                    : projectRepo.findByStatusOrderByCreatedAtDesc(st);
        }
        return projectRepo.search(st, kw);
    }

    private List<ProjectView> filterAndMap(List<ProjectEntity> entities, String kind) {
        Set<String> readable = readableScopeForCurrent();
        return entities.stream().filter(e -> kindMatches(e, kind))
                .filter(e -> readable == null || readable.contains(e.getId()))
                .map(this::toView).toList();
    }

    /** CAP-108 M1 软读边界：有上下文 → require + 可见范围；无上下文（内部异步/机器人）→ null 不过滤。 */
    private Set<String> readableScopeForCurrent() {
        if (ExecutionContextHolder.current().isEmpty() || authz == null) {
            return null;
        }
        authz.require("project.list", ResourceTarget.none());
        return queryScope.readableProjectIdsForCurrent();
    }

    /** CAP-108 M2 软边界：有上下文 → require；无上下文（内部异步/机器人）→ 跳过。 */
    private void requireIfContext(String operationId, ResourceTarget target) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require(operationId, target);
        }
    }

    /**
     * CAP-76 工具用：在 {@link #list(String, String)} 基础上做 keyword 过滤与 limit 截断。
     * 项目数量级小（几十），内存过滤可接受（§6.3）。
     */
    public List<ProjectView> list(String status, String kind, String keyword, int limit) {
        String kw = keyword == null ? null : keyword.trim().toLowerCase(java.util.Locale.ROOT);
        int cap = Math.min(Math.max(limit, 1), 50);
        return list(status, kind).stream()
                .filter(p -> kw == null || kw.isEmpty()
                        || (p.name() != null && p.name().toLowerCase(java.util.Locale.ROOT).contains(kw))
                        || (p.tags() != null && p.tags().stream()
                        .anyMatch(t -> t != null && t.toLowerCase(java.util.Locale.ROOT).contains(kw))))
                .limit(cap)
                .toList();
    }

    private static boolean kindMatches(ProjectEntity e, String kind) {
        if (kind == null || kind.isBlank()) {
            return !ProjectEntity.KIND_WORKLOG.equals(e.getKind());
        }
        if ("ALL".equalsIgnoreCase(kind)) {
            return true;
        }
        return kind.equalsIgnoreCase(e.getKind());
    }

    public ProjectView get(String id) {
        // CAP-108 M1 软读边界：PRIVATE 非成员详情 404；无上下文内部调用保持原样
        if (ExecutionContextHolder.current().isPresent() && authz != null) {
            authz.require("project.read", ResourceTarget.project(id));
        }
        return toView(requireEntity(id));
    }

    public ProjectView create(ProjectRequest req) {
        boolean clone = isClone(req.sourceType());
        ProjectEntity e = new ProjectEntity();
        e.setId(shortId());
        // CAP-29：先 upsert 全局仓库登记（唯一数据源），项目与主库行只关联；
        // CLONE 路径 = 全局克隆目录（<workspace-root>/_global/<slug>-<sha8>），多项目共享同一克隆
        GitRepositoryEntity globalRepo;
        Path repoPath;
        if (clone) {
            validateCloneRemote(req.remoteUrl(), req.integrationId());
            globalRepo = gitRepoService.upsertCloneByRemoteUrl(
                    repoNameFromUrl(req.remoteUrl()), req.remoteUrl().trim(), req.integrationId());
            repoPath = Path.of(globalRepo.getLocalPath());
        } else {
            repoPath = validateRepo(req.path());
            globalRepo = gitRepoService.upsertLocal(repoDirName(repoPath.toString()),
                    repoPath.toString(), null);
        }
        // 路径冲突只约束 LOCAL（CLONE 行走全局表去重，多项目可关联同一仓库）
        if (!clone && projectRepo.countByPath(repoPath.toString()) > 0) {
            throw new DevMindException(ErrorCode.CONFLICT, "该仓库路径已被注册为项目");
        }
        e.setName(req.name().trim());
        e.setPath(repoPath.toString());
        e.setDefaultBranch(blankToNull(req.defaultBranch()));
        e.setTags(joinTags(req.tags()));
        e.setDescription(blankToNull(req.description()));
        e.setStatus(req.status() == null || req.status().isBlank() ? STATUS_ACTIVE : req.status().toUpperCase());
        e.setSourceType(clone ? ProjectRepoEntity.SOURCE_CLONE : ProjectRepoEntity.SOURCE_LOCAL);
        e.setCloneStatus(clone ? globalRepo.getCloneStatus() : null);
        e.setApiDocSource(blankToNull(req.apiDocSource()));
        e.setAutoRegressionOnDeploy(req.autoRegressionOnDeploy() != null && req.autoRegressionOnDeploy());
        e.setAutoBuildOnWiDone(req.autoBuildOnWiDone() != null && req.autoBuildOnWiDone());
        e.setAutoDeployTestOnBuild(req.autoDeployTestOnBuild() != null && req.autoDeployTestOnBuild());
        // CAP-100：创建默认关
        e.setAutoDoneWiOnDev(req.autoDoneWiOnDev() != null && req.autoDoneWiOnDev());
        // CAP-73：创建默认关；配额 null 落库 = 默认 20（getter 兜底）
        e.setVerifyInDevEnabled(req.verifyInDevEnabled() != null && req.verifyInDevEnabled());
        e.setVerifyDailyQuota(req.verifyDailyQuota());
        e.setAgentNodeId(blankToNull(req.agentNodeId()));
        // CAP-62 FR-01：新建项目可见性取配置默认（devmind.project.default-visibility，缺省 PUBLIC）
        e.setVisibility(props.getDefaultVisibility());
        e.setOwnerId(identityService.currentActor());
                e.setCreatedBy(identityService.currentActor());
        Instant now = Instant.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        projectRepo.save(e);
        // CAP-62 FR-01：创建者自动落 OWNER 成员行（"local" 等非真实主体跳过）
        ensureMember(e.getId(), e.getCreatedBy(), ProjectMemberEntity.ROLE_OWNER, e.getCreatedBy());
        // P0-4：注册主库记录（projects.path 为主库镜像）；CAP-29：回填 gitRepoId 关联全局行
        String primaryName = clone ? repoNameFromUrl(req.remoteUrl()) : repoDirName(e.getPath());
        ProjectRepoEntity primary = newRepoRow(e.getId(), primaryName, e.getPath(),
                clone ? req.remoteUrl().trim() : null,
                e.getDefaultBranch(), ProjectRepoEntity.ROLE_CODE, true, 0);
        primary.setGitRepoId(globalRepo.getId());
        if (clone) {
            primary.setSourceType(ProjectRepoEntity.SOURCE_CLONE);
            primary.setIntegrationId(req.integrationId());
            primary.setCloneStatus(globalRepo.getCloneStatus());
        }
        repoRepo.save(primary);
        // CAP-29：克隆触发由 GitRepoService.upsertCloneByRemoteUrl 发 gitrepo.clone-requested，
        // 此处不再发 project.repo.clone-requested（全局行已存在时无需重复克隆）
        log.info("项目已创建: id={} name={} path={} sourceType={} gitRepoId={}",
                e.getId(), e.getName(), e.getPath(), e.getSourceType(), globalRepo.getId());
        return toView(e);
    }

    public ProjectView update(String id, ProjectRequest req) {
        ProjectEntity e = requireEntity(id);
        // CAP-41：WORKLOG 项目收敛危险操作——path/执行节点（亲和红线）/归档均锁定，仅名称/标签/描述可改
        boolean worklog = ProjectEntity.KIND_WORKLOG.equals(e.getKind());
        if (worklog && req.path() != null && !req.path().isBlank() && !req.path().equals(e.getPath())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "工作日志项目的存储位置由系统管理，不可修改");
        }
        if (worklog && req.status() != null && !req.status().isBlank()
                && !req.status().equalsIgnoreCase(e.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "工作日志项目不可归档/停用");
        }
        if (worklog && req.agentNodeId() != null
                && !java.util.Objects.equals(blankToNull(req.agentNodeId()), e.getAgentNodeId())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "工作日志项目的执行节点为亲和节点（日志数据在该节点本地），不可修改");
        }
        boolean cloneProject = ProjectRepoEntity.SOURCE_CLONE.equals(e.getSourceType());
        if (req.path() != null && !req.path().isBlank() && !worklog) {
            if (cloneProject) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "克隆项目的仓库路径由系统管理，不可修改");
            }
            Path repoPath = validateRepo(req.path());
            if (!repoPath.toString().equals(e.getPath()) && projectRepo.countByPath(repoPath.toString()) > 0) {
                throw new DevMindException(ErrorCode.CONFLICT, "该仓库路径已被其他项目注册");
            }
            e.setPath(repoPath.toString());
            // 同步主库记录路径
            repoRepo.findByProjectIdAndIsPrimaryTrue(id).ifPresentOrElse(
                    r -> {
                        r.setPath(e.getPath());
                        r.setUpdatedAt(Instant.now());
                        repoRepo.save(r);
                    },
                    () -> repoRepo.save(newRepoRow(id, repoDirName(e.getPath()), e.getPath(), null,
                            e.getDefaultBranch(), ProjectRepoEntity.ROLE_CODE, true, 0)));
        }
        // CAP-23：克隆项目允许改 remoteUrl/integrationId（镜像到主库记录；不自动重克隆，需显式触发）
        if (cloneProject && req.remoteUrl() != null) {
            validateCloneRemote(req.remoteUrl(), req.integrationId());
            repoRepo.findByProjectIdAndIsPrimaryTrue(id).ifPresent(r -> {
                r.setRemoteUrl(blankToNull(req.remoteUrl()));
                r.setUpdatedAt(Instant.now());
                repoRepo.save(r);
            });
        }
        if (cloneProject && req.integrationId() != null) {
            repoRepo.findByProjectIdAndIsPrimaryTrue(id).ifPresent(r -> {
                r.setIntegrationId(req.integrationId());
                r.setUpdatedAt(Instant.now());
                repoRepo.save(r);
            });
        }
        if (req.name() != null && !req.name().isBlank()) e.setName(req.name().trim());
        if (req.defaultBranch() != null) {
            e.setDefaultBranch(blankToNull(req.defaultBranch()));
            // 默认分支镜像同步到主库记录
            repoRepo.findByProjectIdAndIsPrimaryTrue(id).ifPresent(r -> {
                r.setDefaultBranch(e.getDefaultBranch());
                r.setUpdatedAt(Instant.now());
                repoRepo.save(r);
            });
        }
        if (req.tags() != null) e.setTags(joinTags(req.tags()));
        if (req.description() != null) e.setDescription(blankToNull(req.description()));
        if (req.status() != null && !req.status().isBlank()) {
            e.setStatus(req.status().toUpperCase());
        }
        if (req.apiDocSource() != null) e.setApiDocSource(blankToNull(req.apiDocSource()));
        if (req.autoRegressionOnDeploy() != null) e.setAutoRegressionOnDeploy(req.autoRegressionOnDeploy());
        if (req.autoBuildOnWiDone() != null) e.setAutoBuildOnWiDone(req.autoBuildOnWiDone());
        if (req.autoDeployTestOnBuild() != null) e.setAutoDeployTestOnBuild(req.autoDeployTestOnBuild());
        // CAP-100：不传 = 保持
        if (req.autoDoneWiOnDev() != null) e.setAutoDoneWiOnDev(req.autoDoneWiOnDev());
        // CAP-73：不传 = 保持
        if (req.verifyInDevEnabled() != null) e.setVerifyInDevEnabled(req.verifyInDevEnabled());
        if (req.verifyDailyQuota() != null) {
            if (req.verifyDailyQuota() < 0) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "verifyDailyQuota 不能为负（0 = 不限）");
            }
            e.setVerifyDailyQuota(req.verifyDailyQuota());
        }
        // CAP-21：不传 = 保持，空串 = 清除默认节点回本机（同 apiDocSource 约定）
        if (req.agentNodeId() != null) e.setAgentNodeId(blankToNull(req.agentNodeId()));
        e.setUpdatedAt(Instant.now());
        projectRepo.save(e);
        return toView(e);
    }

    /** 删除项目：级联清理仓库/研发主线（需求/工作单元/方案/关系）/环境/构建步骤/发版配置/锁。 */
    @Transactional
    public void delete(String id) {
        ProjectEntity e = requireEntity(id);
        // CAP-41：WORKLOG 项目禁止删除——runner 侧日志数据（{user.home}/worklog/<user>）会失去归属
        if (ProjectEntity.KIND_WORKLOG.equals(e.getKind())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "工作日志项目不可删除（runner 节点上的日志数据会失去归属）");
        }
        repoRepo.deleteByProjectId(id);
        relationRepo.deleteByProjectId(id);
        workItemRepo.deleteByProjectId(id);
        designRepo.deleteByProjectId(id);
        requirementRepo.deleteByProjectId(id);
        environmentRepo.deleteByProjectId(id);
        stepRepo.deleteByProjectId(id);
        releaseRepo.deleteByProjectId(id);
        lockRepo.deleteById(id);
        if (memberRepo != null) {
            memberRepo.deleteByProjectId(id);
        }
        projectRepo.delete(e);
        // CAP-23：克隆项目不删磁盘目录，与 deleteRepo"不删除磁盘上的仓库"语义一致
        if (ProjectRepoEntity.SOURCE_CLONE.equals(e.getSourceType())) {
            log.warn("克隆项目已删除，工作区目录保留待人工清理: {}", workspaceRoot().resolve(id));
        }
        log.info("项目已删除: id={} name={}", id, e.getName());
    }

    // ---------------- CAP-41 WORKLOG 项目（工作日志空间） ----------------

    /** 按归属用户查 WORKLOG 项目（每用户至多一个）。 */
    public Optional<ProjectEntity> findWorklogByOwner(String ownerId) {
        return projectRepo.findByKindAndOwnerId(ProjectEntity.KIND_WORKLOG, ownerId);
    }

    /**
     * CAP-41 FR-01：懒创建用户 WORKLOG 项目（幂等——已存在直接返回，亲和节点不回改）。
     * path 存逻辑占位 {@code worklog://<owner>}（真实目录在 runner 侧 {user.home}/worklog/<owner>），
     * 无仓库行、无 git 校验；亲和节点创建时固化进 agent_node_id（事实源在节点本地，不可改）。
     */
    public synchronized ProjectView ensureWorklogProject(String ownerId, String agentNodeId) {
        Optional<ProjectEntity> existing = findWorklogByOwner(ownerId);
        if (existing.isPresent()) {
            return toView(existing.get());
        }
        ProjectEntity e = new ProjectEntity();
        e.setId(shortId());
        e.setName("工作日志");
        e.setPath("worklog://" + ownerId);
        e.setKind(ProjectEntity.KIND_WORKLOG);
        // CAP-62：WORKLOG 恒 PRIVATE 且唯一成员 = 归属用户
        e.setVisibility(ProjectEntity.VISIBILITY_PRIVATE);
        e.setStatus(STATUS_ACTIVE);
        e.setAgentNodeId(agentNodeId);
        e.setOwnerId(ownerId);
        e.setCreatedBy(ownerId);
        Instant now = Instant.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        projectRepo.save(e);
        ensureMember(e.getId(), ownerId, ProjectMemberEntity.ROLE_OWNER, ownerId);
        log.info("CAP-41 WORKLOG 项目已创建: id={} owner={} affinityNode={}", e.getId(), ownerId, agentNodeId);
        return toView(e);
    }

    // ---------------- 会话兼容 ----------------

    /** 会话按 projectId 取项目；缺失抛 NOT_FOUND。 */
    public Project requireProject(String projectId) {
        return toRecord(requireEntity(projectId));
    }

    /**
     * 会话归属解析的项目级兜底（CAP-42 FR-06 回退链末段）：项目 ownerId → createdBy；
     * 项目不存在或两者皆空返回 null（不抛——兜底链语义是「取不到就继续落空」）。
     */
    public String fallbackOwner(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return null;
        }
        return projectRepo.findById(projectId)
                .map(e -> e.getOwnerId() != null && !e.getOwnerId().isBlank()
                        ? e.getOwnerId() : e.getCreatedBy())
                .orElse(null);
    }

    /** 缺省项目（种子 default 或第一个 ACTIVE）；无项目时返回 null（fake 模式）。 */
    public Project defaultProject() {
        return projectRepo.findById("default")
                .or(() -> projectRepo.findAllByOrderByCreatedAtDesc().stream().findFirst())
                .map(this::toRecord).orElse(null);
    }

    // ---------------- 项目仓库（P0-4 多库模型） ----------------

    public List<RepoView> listRepos(String projectId) {
        requireEntity(projectId);
        return repoRepo.findByProjectIdOrderBySortOrderAscIdAsc(projectId).stream().map(this::toRepoView).toList();
    }

    /** 项目主库记录；无仓库记录时抛 NOT_FOUND。 */
    public ProjectRepoEntity primaryRepo(String projectId) {
        return repoRepo.findByProjectIdAndIsPrimaryTrue(projectId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "项目无主库: " + projectId));
    }

    public RepoView addRepo(String projectId, RepoRequest req) {
        requireEntity(projectId);
        boolean clone = isClone(req.sourceType());
        // CAP-29：项目添加仓库 = 全局登记表 upsert + 关联（不复制）；全局行是唯一数据源
        GitRepositoryEntity globalRepo;
        if (clone) {
            validateCloneRemote(req.remoteUrl(), req.integrationId());
            globalRepo = gitRepoService.upsertCloneByRemoteUrl(
                    req.name().trim(), req.remoteUrl().trim(), req.integrationId());
        } else {
            Path localPath = validateRepo(req.path());
            globalRepo = gitRepoService.upsertLocal(req.name().trim(), localPath.toString(), req.remoteUrl());
        }
        String repoPath = globalRepo.getLocalPath();
        if (repoRepo.countByProjectIdAndPath(projectId, repoPath) > 0) {
            throw new DevMindException(ErrorCode.CONFLICT, "该仓库已在项目仓库列表中");
        }
        boolean makePrimary = Boolean.TRUE.equals(req.primary()) || repoRepo.countByProjectId(projectId) == 0;
        ProjectRepoEntity r = newRepoRow(projectId, req.name().trim(), repoPath,
                blankToNull(req.remoteUrl()),
                req.defaultBranch() != null && !req.defaultBranch().isBlank()
                        ? req.defaultBranch().trim() : globalRepo.getDefaultBranch(),
                normalizeRole(req.role()), makePrimary, req.sortOrder() == null ? 0 : req.sortOrder());
        r.setGitRepoId(globalRepo.getId());
        if (clone) {
            r.setSourceType(ProjectRepoEntity.SOURCE_CLONE);
            r.setIntegrationId(req.integrationId());
            // 初始状态镜像全局行（新行=CLONING，已存在 READY 行立即可用）
            r.setCloneStatus(globalRepo.getCloneStatus());
            r.setCloneError(globalRepo.getCloneError());
        }
        if (makePrimary) {
            clearPrimary(projectId);
        }
        RepoView view = toRepoView(repoRepo.save(r));
        if (makePrimary) {
            syncPrimaryMirror(projectId);
        }
        // CAP-29：克隆由全局行 upsert 时发 gitrepo.clone-requested 触发，此处不再发项目级事件
        log.info("项目仓库已添加: projectId={} name={} path={} primary={} sourceType={} gitRepoId={}",
                projectId, r.getName(), r.getPath(), makePrimary, r.getSourceType(), globalRepo.getId());
        return view;
    }

    public RepoView updateRepo(String projectId, Long repoId, RepoRequest req) {
        ProjectRepoEntity r = requireRepo(projectId, repoId);
        boolean clone = ProjectRepoEntity.SOURCE_CLONE.equals(r.getSourceType());
        if (req.path() != null && !req.path().isBlank()) {
            if (clone) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "克隆仓库的本地路径由系统管理，不可修改");
            }
            Path repoPath = validateRepo(req.path());
            if (!repoPath.toString().equals(r.getPath())
                    && repoRepo.countByProjectIdAndPath(projectId, repoPath.toString()) > 0) {
                throw new DevMindException(ErrorCode.CONFLICT, "该仓库已在项目仓库列表中");
            }
            r.setPath(repoPath.toString());
        }
        if (req.name() != null && !req.name().isBlank()) r.setName(req.name().trim());
        if (req.remoteUrl() != null) {
            // CAP-23：改 remoteUrl/integrationId 后不自动重克隆，前端引导用户显式"重新克隆"
            if (clone && !req.remoteUrl().isBlank()) {
                validateCloneRemote(req.remoteUrl(),
                        req.integrationId() != null ? req.integrationId() : r.getIntegrationId());
            }
            r.setRemoteUrl(blankToNull(req.remoteUrl()));
        }
        if (req.integrationId() != null) r.setIntegrationId(req.integrationId());
        if (req.defaultBranch() != null) r.setDefaultBranch(blankToNull(req.defaultBranch()));
        if (req.role() != null && !req.role().isBlank()) r.setRole(normalizeRole(req.role()));
        if (req.sortOrder() != null) r.setSortOrder(req.sortOrder());
        // CAP-29 惰性关联：存量 LOCAL 行补登全局表；CLONE 旧行继续走 per-project 克隆不回填
        // （旧行 path 指向项目私有目录，与全局克隆目录不一致，链接会造成状态语义混乱）
        if (r.getGitRepoId() == null && !clone) {
            r.setGitRepoId(gitRepoService.upsertLocal(r.getName(), r.getPath(), r.getRemoteUrl()).getId());
        }
        r.setUpdatedAt(Instant.now());
        if (Boolean.TRUE.equals(req.primary()) && !Boolean.TRUE.equals(r.getIsPrimary())) {
            clearPrimary(projectId);
            r.setIsPrimary(true);
        }
        RepoView view = toRepoView(repoRepo.save(r));
        if (Boolean.TRUE.equals(r.getIsPrimary())) {
            syncPrimaryMirror(projectId);
        }
        return view;
    }

    /** 删除仓库：项目至少保留一个仓库；主库不能删（先把其他仓库设为主库）。 */
    public void deleteRepo(String projectId, Long repoId) {
        ProjectRepoEntity r = requireRepo(projectId, repoId);
        if (repoRepo.countByProjectId(projectId) <= 1) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目至少保留一个仓库");
        }
        if (Boolean.TRUE.equals(r.getIsPrimary())) {
            throw new DevMindException(ErrorCode.CONFLICT, "主库不能直接删除，请先将其他仓库设为主库");
        }
        repoRepo.delete(r);
        log.info("项目仓库已删除: projectId={} repoId={} path={}", projectId, repoId, r.getPath());
    }

    /** 指定主库：清除其他主库标记并同步 projects.path/default_branch 镜像。 */
    public RepoView setPrimaryRepo(String projectId, Long repoId) {
        ProjectRepoEntity r = requireRepo(projectId, repoId);
        clearPrimary(projectId);
        r.setIsPrimary(true);
        r.setUpdatedAt(Instant.now());
        RepoView view = toRepoView(repoRepo.save(r));
        syncPrimaryMirror(projectId);
        log.info("项目主库已切换: projectId={} repoId={} path={}", projectId, repoId, r.getPath());
        return view;
    }

    private ProjectRepoEntity requireRepo(String projectId, Long repoId) {
        return repoRepo.findById(repoId)
                .filter(x -> x.getProjectId().equals(projectId))
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "项目仓库不存在: " + repoId));
    }

    private void clearPrimary(String projectId) {
        for (ProjectRepoEntity x : repoRepo.findByProjectIdOrderBySortOrderAscIdAsc(projectId)) {
            if (Boolean.TRUE.equals(x.getIsPrimary())) {
                x.setIsPrimary(false);
                x.setUpdatedAt(Instant.now());
                repoRepo.save(x);
            }
        }
    }

    /** projects.path / default_branch 作为主库镜像列，供既有消费方（会话/构建/摘要扫描）无感使用。
     *  CAP-23：同时镜像 source_type/clone_status；public 供 integration 模块克隆状态变化时回写。 */
    public void syncPrimaryMirror(String projectId) {
        ProjectEntity p = requireEntity(projectId);
        repoRepo.findByProjectIdAndIsPrimaryTrue(projectId).ifPresent(r -> {
            p.setPath(r.getPath());
            p.setDefaultBranch(r.getDefaultBranch());
            p.setSourceType(r.getSourceType());
            p.setCloneStatus(ProjectRepoEntity.SOURCE_CLONE.equals(r.getSourceType()) ? r.getCloneStatus() : null);
            p.setUpdatedAt(Instant.now());
            projectRepo.save(p);
        });
    }

    private ProjectRepoEntity newRepoRow(String projectId, String name, String path, String remoteUrl,
                                         String defaultBranch, String role, boolean primary, int sortOrder) {
        ProjectRepoEntity r = new ProjectRepoEntity();
        r.setProjectId(projectId);
        r.setName(name);
        r.setPath(path);
        r.setRemoteUrl(remoteUrl);
        r.setDefaultBranch(defaultBranch);
        r.setRole(role);
        r.setIsPrimary(primary);
        r.setSortOrder(sortOrder);
        Instant now = Instant.now();
        r.setCreatedAt(now);
        r.setUpdatedAt(now);
        return r;
    }

    private String normalizeRole(String role) {
        if (role == null || role.isBlank()) {
            return ProjectRepoEntity.ROLE_CODE;
        }
        String r = role.trim().toUpperCase();
        if (!r.equals(ProjectRepoEntity.ROLE_CODE) && !r.equals(ProjectRepoEntity.ROLE_DOCS)
                && !r.equals(ProjectRepoEntity.ROLE_CONFIG)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "仓库角色仅支持 CODE/DOCS/CONFIG: " + role);
        }
        return r;
    }

    private String repoDirName(String path) {
        Path p = Path.of(path);
        Path fileName = p.getFileName();
        return fileName == null ? path : fileName.toString();
    }

    // ---------------- 上下文摘要（FR-07） ----------------

    public ContextSummaryView getSummary(String id) {
        ProjectEntity e = requireEntity(id);
        return new ContextSummaryView(id, e.getContextSummary() == null ? "" : e.getContextSummary(),
                e.getSummaryGeneratedAt());
    }

    /** 重新扫描仓库生成摘要（自动覆盖，可随后人工修正）。 */
    public ContextSummaryView refreshSummary(String id) {
        ProjectEntity e = requireEntity(id);
        String summary = repoScanner.scan(Path.of(e.getPath()));
        e.setContextSummary(summary);
        e.setSummaryGeneratedAt(Instant.now());
        e.setUpdatedAt(Instant.now());
        projectRepo.save(e);
        log.info("项目上下文已重新扫描: id={} len={}", id, summary.length());
        return new ContextSummaryView(id, summary, e.getSummaryGeneratedAt());
    }

    /** 人工修正摘要。 */
    public ContextSummaryView updateSummary(String id, String text) {
        ProjectEntity e = requireEntity(id);
        e.setContextSummary(text == null ? "" : text);
        e.setSummaryGeneratedAt(e.getSummaryGeneratedAt() == null ? Instant.now() : e.getSummaryGeneratedAt());
        e.setUpdatedAt(Instant.now());
        projectRepo.save(e);
        return new ContextSummaryView(id, e.getContextSummary(), e.getSummaryGeneratedAt());
    }

    // ---------------- 构建配置（FR-04） ----------------

    public List<BuildStepView> listBuildSteps(String projectId) {
        requireIfContext("build.read", ResourceTarget.project(projectId));
        requireEntity(projectId);
        return stepRepo.findByProjectIdOrderBySortOrderAsc(projectId).stream().map(this::toStepView).toList();
    }

    public BuildStepView addBuildStep(String projectId, BuildStepRequest req) {
        requireIfContext("build.manage", ResourceTarget.project(projectId));
        requireEntity(projectId);
        BuildStepEntity s = new BuildStepEntity();
        applyStep(s, req);
        s.setProjectId(projectId);
        Instant now = Instant.now();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        return toStepView(stepRepo.save(s));
    }

    public BuildStepView updateBuildStep(String projectId, Long stepId, BuildStepRequest req) {
        requireIfContext("build.manage", ResourceTarget.project(projectId));
        BuildStepEntity s = stepRepo.findById(stepId)
                .filter(x -> x.getProjectId().equals(projectId))
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "构建步骤不存在: " + stepId));
        applyStep(s, req);
        s.setUpdatedAt(Instant.now());
        return toStepView(stepRepo.save(s));
    }

    public void deleteBuildStep(String projectId, Long stepId) {
        requireIfContext("build.manage", ResourceTarget.project(projectId));
        stepRepo.deleteById(stepId);
    }

    /** 整表替换：按序更新/新增/删除，用于拖拽排序后一次提交。 */
    @Transactional
    public List<BuildStepView> replaceBuildSteps(String projectId, List<BuildStepRequest> steps) {
        requireIfContext("build.manage", ResourceTarget.project(projectId));
        requireEntity(projectId);
        stepRepo.deleteByProjectId(projectId);
        List<BuildStepView> views = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            BuildStepEntity s = new BuildStepEntity();
            applyStep(s, steps.get(i));
            s.setProjectId(projectId);
            s.setSortOrder(i);
            Instant now = Instant.now();
            s.setCreatedAt(now);
            s.setUpdatedAt(now);
            views.add(toStepView(stepRepo.save(s)));
        }
        return views;
    }

    // ---------------- 发版配置（FR-05） ----------------

    public ReleaseConfigView getReleaseConfig(String projectId) {
        requireIfContext("release.read", ResourceTarget.project(projectId));
        requireEntity(projectId);
        return releaseRepo.findByProjectId(projectId).map(this::toReleaseView).orElse(null);
    }

    public ReleaseConfigView saveReleaseConfig(String projectId, ReleaseConfigRequest req) {
        requireIfContext("release.config", ResourceTarget.project(projectId));
        requireEntity(projectId);
        ReleaseConfigEntity e = releaseRepo.findByProjectId(projectId).orElseGet(() -> {
            ReleaseConfigEntity n = new ReleaseConfigEntity();
            n.setProjectId(projectId);
            n.setCreatedAt(Instant.now());
            return n;
        });
        e.setNexusRepo(blankToNull(req.nexusRepo()));
        e.setScriptTemplateRef(blankToNull(req.scriptTemplateRef()));
        e.setVersionRule(blankToNull(req.versionRule()));
        String executor = req.executor() == null || req.executor().isBlank()
                ? "LOCAL" : req.executor().trim().toUpperCase();
        e.setExecutor("AGENT".equals(executor) ? "AGENT" : "LOCAL");
        e.setAgentNodeId(blankToNull(req.agentNodeId()));
        e.setUpdatedAt(Instant.now());
        return toReleaseView(releaseRepo.save(e));
    }

    // ---------------- 项目锁定（FR-09） ----------------

    public ProjectLockView getLock(String projectId) {
        requireEntity(projectId);
        return toLockView(lockOrCreate(projectId));
    }

    public ProjectLockView updateLock(String projectId, LockRequest req) {
        requireEntity(projectId);
        ProjectLockEntity l = lockOrCreate(projectId);
        if (req.maxConcurrent() != null && req.maxConcurrent() > 0) {
            l.setMaxConcurrent(req.maxConcurrent());
            if (l.getActiveWrites() > l.getMaxConcurrent()) {
                l.setActiveWrites(l.getMaxConcurrent());
            }
        }
        l.setUpdatedAt(Instant.now());
        lockRepo.save(l);
        return toLockView(l);
    }

    /** 抢占一个写配额；已达上限抛 CONFLICT（Orchestrator 用）。 */
    public synchronized ProjectLockView claimWrite(String projectId) {
        requireEntity(projectId);
        ProjectLockEntity l = lockOrCreate(projectId);
        if (l.getActiveWrites() >= l.getMaxConcurrent()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "项目 " + projectId + " 并发写已达上限 " + l.getMaxConcurrent());
        }
        l.setActiveWrites(l.getActiveWrites() + 1);
        l.setUpdatedAt(Instant.now());
        return toLockView(lockRepo.save(l));
    }

    /** 释放一个写配额。 */
    public synchronized ProjectLockView releaseWrite(String projectId) {
        requireEntity(projectId);
        ProjectLockEntity l = lockOrCreate(projectId);
        if (l.getActiveWrites() > 0) {
            l.setActiveWrites(l.getActiveWrites() - 1);
        }
        l.setUpdatedAt(Instant.now());
        return toLockView(lockRepo.save(l));
    }

    // ---------------- worktree 列表（FR-08） ----------------

    public List<WorktreeView> listWorktrees(String projectId) {
        ProjectEntity e = requireEntity(projectId);
        Path repo = Path.of(e.getPath());
        Path root = worktreeRoot(repo);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<WorktreeView> views = new ArrayList<>();
        try (var stream = Files.list(root)) {
            stream.filter(Files::isDirectory).forEach(dir -> {
                if (!Files.exists(dir.resolve(".git"))) {
                    return; // 不是 worktree（.git 应为文件）
                }
                String branch = gitBranch(dir);
                views.add(new WorktreeView(dir.toString(), branch, dir.getFileName().toString()));
            });
        } catch (IOException ex) {
            log.warn("列出 worktree 失败: {} err={}", root, ex.getMessage());
        }
        views.sort((a, b) -> a.path().compareTo(b.path()));
        return views;
    }

    // ---------------- 内部 ----------------

    private Path worktreeRoot(Path repo) {
        if (worktreeProps.getRoot() != null && !worktreeProps.getRoot().isBlank()) {
            return Path.of(worktreeProps.getRoot()).toAbsolutePath().normalize();
        }
        return repo.resolve(".devmind").resolve("worktrees").toAbsolutePath().normalize();
    }

    private String gitBranch(Path wt) {
        try {
            ProcessBuilder pb = new ProcessBuilder("git", "-C", wt.toString(), "rev-parse", "--abbrev-ref", "HEAD");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.waitFor(20, TimeUnit.SECONDS)) {
                return out.isBlank() ? "?" : out;
            }
            p.destroyForcibly();
            return "?";
        } catch (Exception e) {
            return "?";
        }
    }

    private ProjectLockEntity lockOrCreate(String projectId) {
        return lockRepo.findById(projectId).orElseGet(() -> {
            ProjectLockEntity n = new ProjectLockEntity();
            n.setProjectId(projectId);
            n.setMaxConcurrent(Math.max(1, props.getDefaultMaxConcurrent()));
            n.setActiveWrites(0);
            n.setUpdatedAt(Instant.now());
            return lockRepo.save(n);
        });
    }

    private void applyStep(BuildStepEntity s, BuildStepRequest req) {
        s.setSortOrder(req.sortOrder());
        s.setName(blankToNull(req.name()));
        s.setCommand(req.command());
        s.setWorkingDir(blankToNull(req.workingDir()));
        s.setLocation(req.location() == null || req.location().isBlank() ? "LOCAL" : req.location().toUpperCase());
    }

    private Path validateRepo(String path) {
        if (path == null || path.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目仓库路径不能为空");
        }
        Path repo = Path.of(path).toAbsolutePath().normalize();
        if (!isGitRepo(repo)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不是有效的 git 仓库: " + repo);
        }
        return repo;
    }

    // ---------------- CAP-23 克隆模式内部 ----------------

    private boolean isClone(String sourceType) {
        return ProjectRepoEntity.SOURCE_CLONE.equalsIgnoreCase(sourceType == null ? "" : sourceType.trim());
    }

    /**
     * 克隆远端地址轻量校验（与 integration 模块 GitRemoteOps 口径一致）：
     * 仅 http/https；ssh 明确拒绝；file:// 仅在匿名（无集成实例）时放行，供本地验证/内网通道。
     * Integration 存在性/类型/host 一致性由 integration 模块在克隆启动时校验（project 不能反向依赖）。
     */
    private void validateCloneRemote(String remoteUrl, Long integrationId) {
        if (remoteUrl == null || remoteUrl.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "克隆模式 remoteUrl 不能为空");
        }
        String url = remoteUrl.trim();
        if (url.startsWith("git@") || url.startsWith("ssh://")) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "仅支持 http/https 远端（PAT 注入），不支持 ssh 形式：" + url);
        }
        java.net.URI uri;
        try {
            uri = java.net.URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "remoteUrl 不是合法 URL：" + url);
        }
        String scheme = uri.getScheme();
        if ("file".equalsIgnoreCase(scheme)) {
            if (integrationId != null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "file:// 仅支持匿名克隆（不可选择集成实例）");
            }
            return;
        }
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "remoteUrl 协议仅支持 http/https：" + url);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "remoteUrl 缺少主机名：" + url);
        }
    }

    private Path workspaceRoot() {
        return Path.of(props.getWorkspaceRoot()).toAbsolutePath().normalize();
    }

    /** repo 子目录名白名单字符 [a-zA-Z0-9._-]，其余替换为 -。 */
    private String sanitizeDirName(String name) {
        String s = name.replaceAll("[^a-zA-Z0-9._-]", "-");
        return s.isBlank() ? "repo" : s;
    }

    /** 从远端 URL 推导仓库名（去 .git 后缀取最后一段），供克隆主库命名。 */
    private String repoNameFromUrl(String remoteUrl) {
        String url = remoteUrl.trim();
        int q = url.indexOf('?');
        if (q > 0) {
            url = url.substring(0, q);
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        if (url.endsWith(".git")) {
            url = url.substring(0, url.length() - 4);
        }
        int slash = url.lastIndexOf('/');
        String name = slash >= 0 ? url.substring(slash + 1) : url;
        return name.isBlank() ? "main" : sanitizeDirName(name);
    }

    private boolean isGitRepo(Path repo) {
        return Files.isDirectory(repo.resolve(".git")) || Files.isRegularFile(repo.resolve(".git"));
    }

    private ProjectEntity requireEntity(String id) {
        return projectRepo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "项目不存在: " + id));
    }

    private Project toRecord(ProjectEntity e) {
        return new Project(e.getId(), e.getName(), e.getPath(), e.getDefaultBranch(), splitTags(e.getTags()),
                e.getAgentNodeId(), e.getKind(), e.getOwnerId());
    }

    private ProjectView toView(ProjectEntity e) {
        return new ProjectView(e.getId(), e.getName(), e.getPath(), e.getDefaultBranch(),
                splitTags(e.getTags()), e.getDescription(), e.getStatus(), e.getSourceType(), e.getCloneStatus(),
                e.getApiDocSource(),
                e.getAutoRegressionOnDeploy(), e.isAutoBuildOnWiDone(), e.isAutoDeployTestOnBuild(),
                e.getAgentNodeId(), e.getContextSummary(), e.getSummaryGeneratedAt(),
                e.getOwnerId(), e.getVisibility(), e.getKind(), e.isVerifyInDevEnabled(), e.getVerifyDailyQuota(),
                e.isAutoDoneWiOnDev(),
                e.getCreatedAt(), e.getUpdatedAt(), writableForCurrent(e.getId()));
    }

    /**
     * CAP-62 FR-05 writable 视图标记：与 PROJECT_WRITE 策略同一事实源（{@link ProjectAccess#canWrite}），
     * 主体解析与授权引擎同一入口（{@link SubjectResolver}）。无执行上下文（内部异步/开放 API）或
     * 主体不可解析 → null（调用方/前端按不判定处理，不误锁）。
     */
    private Boolean writableForCurrent(String projectId) {
        var ctx = ExecutionContextHolder.current().orElse(null);
        if (ctx == null || projectAccess == null || subjects == null) {
            return null;
        }
        try {
            var resolution = subjects.resolve(ctx);
            return resolution.resolved() ? projectAccess.canWrite(resolution.subject(), projectId).allowed() : null;
        } catch (Exception ex) {
            log.debug("writable 标记判定失败（按不判定处理）: project={} err={}", projectId, ex.getMessage());
            return null;
        }
    }

    private RepoView toRepoView(ProjectRepoEntity r) {
        return new RepoView(r.getId(), r.getProjectId(), r.getName(), r.getPath(), r.getSourceType(),
                r.getRemoteUrl(), r.getIntegrationId(),
                r.getDefaultBranch(), r.getRole(), Boolean.TRUE.equals(r.getIsPrimary()), r.getSortOrder(),
                r.getCloneStatus(), r.getCloneError(), r.getClonedAt(),
                r.getCreatedAt(), r.getUpdatedAt());
    }

    private BuildStepView toStepView(BuildStepEntity s) {
        return new BuildStepView(s.getId(), s.getProjectId(), s.getSortOrder(), s.getName(),
                s.getCommand(), s.getWorkingDir(), s.getLocation());
    }

    private ReleaseConfigView toReleaseView(ReleaseConfigEntity e) {
        return new ReleaseConfigView(e.getId(), e.getProjectId(), e.getNexusRepo(),
                e.getScriptTemplateRef(), e.getVersionRule(), e.getExecutor(), e.getAgentNodeId());
    }

    private ProjectLockView toLockView(ProjectLockEntity l) {
        return new ProjectLockView(l.getProjectId(), l.getActiveWrites(), l.getMaxConcurrent());
    }

    private String joinTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) {
            return "";
        }
        return String.join(",", tags.stream().map(String::trim).filter(t -> !t.isBlank()).distinct().toList());
    }

    private List<String> splitTags(String tags) {
        if (tags == null || tags.isBlank()) {
            return List.of();
        }
        return Arrays.stream(tags.split(",")).map(String::trim).filter(t -> !t.isBlank()).toList();
    }

    private String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private String shortId() {
        String base = "abcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            sb.append(base.charAt(ThreadLocalRandom.current().nextInt(base.length())));
        }
        return sb.toString();
    }
}
