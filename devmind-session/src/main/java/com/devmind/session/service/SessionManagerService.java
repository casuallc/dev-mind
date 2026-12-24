package com.devmind.session.service;

import com.devmind.common.agent.AgentEventFrame;
import com.devmind.common.agent.AgentLaunchCommand;
import com.devmind.common.agent.AgentNodeConnector;
import com.devmind.common.agent.AgentCollectResult;
import com.devmind.common.agent.AgentProtocol;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.agent.FinalizeResult;
import com.devmind.common.agent.InputFile;
import com.devmind.common.agent.InputImage;
import com.devmind.common.agent.TerminalExecResult;
import com.devmind.common.agent.WorkspaceQueryResult;
import com.devmind.common.agent.WorkspaceReleaseResult;
import com.devmind.common.attachment.AttachmentContentResolver;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.common.event.SimpleDomainEvent;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.auth.IdentityService;
import com.devmind.common.integration.GitIdentityProvider;
import com.devmind.common.integration.GitIdentityProvider.GitAuthor;
import com.devmind.common.integration.RepoGitGateway;
import com.devmind.common.notification.NotificationEvent;
import com.devmind.notification.NotificationPublisher;
import com.devmind.project.WorktreeManager;
import com.devmind.project.workspace.WorkspaceService;
import com.devmind.project.RequirementService;
import com.devmind.project.WorkItemService;
import com.devmind.project.event.RequirementDeletedEvent;
import com.devmind.project.event.RequirementTerminalEvent;
import com.devmind.project.model.Project;
import com.devmind.project.model.ProjectEntity;
import com.devmind.project.model.RequirementEntity;
import com.devmind.project.model.WorkItemEntity;
import com.devmind.project.dto.RepoView;
import com.devmind.project.dto.WorkItemRequest;
import com.devmind.project.dto.WorkItemView;
import com.devmind.project.ProjectService;
import com.devmind.project.authz.ProjectQueryScope;
import com.devmind.session.config.SessionProperties;
import com.devmind.session.dto.CreateSessionRequest;
import com.devmind.session.dto.AttachmentRef;
import com.devmind.session.dto.CollectResultView;
import com.devmind.session.dto.OutputContentView;
import com.devmind.session.dto.OutputFileView;
import com.devmind.session.dto.RepoDiffView;
import com.devmind.session.dto.SessionPageView;
import com.devmind.session.dto.SessionView;
import com.devmind.session.model.SessionEntity;
import com.devmind.common.agent.SessionEvent;
import com.devmind.common.agent.SessionEventPreview;
import com.devmind.session.model.SessionEventEntity;
import com.devmind.common.agent.runtime.SessionState;
import com.devmind.session.model.SessionRepoEntity;
import com.devmind.session.model.SessionScenarioEntity;
import com.devmind.session.model.TerminalWorkspaceEntity;
import com.devmind.session.repo.SessionEventRepository;
import com.devmind.session.repo.SessionRepoRepository;
import com.devmind.session.repo.SessionRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.devmind.common.agent.runtime.RemoteSessionRuntime;
import com.devmind.common.agent.runtime.RuntimeListener;
import com.devmind.common.agent.runtime.TurnUsage;
import com.devmind.common.usage.UsageRecordSink;
import com.devmind.session.runtime.SessionEventSaver;
import com.devmind.common.agent.runtime.SessionHandle;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * 会话生命周期入口：create/list/get/events/input/authorize/suspend/resume/kill/diff/worktree/模板。
 * 持有运行时注册表，协调节点路由/上下文包/事件落库/通知。
 * CAP-34 FR-02：服务端零执行——所有会话路由到 runner 节点，无本机分支。
 */
@Service
public class SessionManagerService {

    private static final Logger log = LoggerFactory.getLogger(SessionManagerService.class);

    /** CAP-50：事件补拉默认条数与硬上限（limit&lt;=0 走默认）。开流式后一轮就有几百条增量。 */
    static final int DEFAULT_EVENT_LIMIT = 2000;

    /** CAP-68：单条消息文件附件上限（图片不限个数——附件模块本身已限单文件 20MB） */
    static final int MAX_INPUT_FILES = 5;
    static final int MAX_EVENT_LIMIT = 20_000;

    /** REQ-23：列表「活跃恒在」合并的状态集（与前端 shared/chat/stateMeta 的 ACTIVE_STATES 对齐） */
    private static final List<String> ACTIVE_LIST_STATUSES = List.of(
            SessionState.RUNNING.name(), SessionState.WAITING_INPUT.name(), SessionState.WAITING_AUTH.name());

    private final IdentityService identityService;
    private final ProjectService projectService;
    private final WorkItemService workItemService;
    private final RequirementService requirementService;
    private final WorktreeManager worktreeManager;
    private final WorkspaceService workspaceService;
    /** CAP-34 FR-03：上下文包装配（launch 帧 contextManifest + runner HTTP 拉包的供给侧） */
    private final SessionContextService sessionContextService;
    private final NotificationPublisher notificationPublisher;
    private final DomainEventPublisher eventPublisher;
    private final SessionRepository sessionRepo;
    private final SessionEventRepository eventRepo;
    /** CAP-33：场景解析/渲染/预设（session_templates 升级版；同槽位替换原 templateRepo） */
    private final ScenarioService scenarioService;
    /** CAP-31：会话仓库快照（session_repos，创建时从 project_repos 拷值） */
    private final SessionRepoRepository sessionRepoRepo;
    /** CAP-115：终端工作区登记（create 反向占用预检用） */
    private final com.devmind.session.repo.TerminalWorkspaceRepository terminalWorkspaceRepo;
    private final SessionEventSaver eventSaver;
    private final SessionProperties props;
    private final ObjectMapper mapper;
    /** CAP-21：远程节点连接（devmind-agent 装配时可用；ObjectProvider 探测防循环依赖） */
    private final ObjectProvider<AgentNodeConnector> connectorProvider;
    /** CAP-24：Git 提交身份解析（devmind-integration 装配时可用；未装配回退系统 git 配置） */
    private final ObjectProvider<GitIdentityProvider> gitIdentityProvider;
    /** CAP-25：远程工作区凭据解析（devmind-integration 装配时可用；未装配/无凭据降级为节点自理） */
    private final ObjectProvider<RepoGitGateway> repoGitGateway;
    /** CAP-31：远程会话 diff（服务端克隆缓存 fetch + git diff） */
    private final RemoteDiffService remoteDiffService;
    /** 启动期存量清理的事务边界（@PostConstruct 不经代理，@Transactional 不生效） */
    private final PlatformTransactionManager txManager;
    /** CAP-39：会话产出读取（runner 回传的 session_outputs） */
    private final SessionOutputService outputService;
    /** CAP-68：附件内容解析（devmind-attachment 装配时可用；未装配时带附件的输入报错，不静默丢） */
    private final ObjectProvider<AttachmentContentResolver> attachmentResolverProvider;
    /** 逐回合用量账本（devmind-usage 装配时可用；未装配时只记累计列） */
    private final ObjectProvider<UsageRecordSink> usageRecordSinkProvider;
    /** CAP-115 M3：收口下发公共段（协议门控 + specs 校验 + 阻塞等 ack），会话/终端工作区共用 */
    private final WorkspaceFinalizeCore workspaceFinalizeCore;
    /** CAP-108 M2：核心授权（软边界——有可信上下文才 require，见 requireIfContext） */
    private final AuthorizationService authz;
    /** CAP-108 M2：列表可读项目范围（null = 无上下文不过滤；空集 = 主体不可解析宁可空列表） */
    private final ProjectQueryScope queryScope;

    /** 运行中会话注册表（本地/远程统一句柄）。 */
    private final Map<String, SessionHandle> runtimes = new ConcurrentHashMap<>();
    /** 服务端重启后、runner hello 对账前建立的 WS 订阅；键 = 会话，值 = 待挂接消费者。 */
    private final Map<String, Set<Consumer<SessionEvent>>> pendingRemoteSubs = new ConcurrentHashMap<>();

    public SessionManagerService(IdentityService identityService,
                                 ProjectService projectService,
                                 WorkItemService workItemService,
                                 RequirementService requirementService,
                                 WorktreeManager worktreeManager,
                                 WorkspaceService workspaceService,
                                 SessionContextService sessionContextService,
                                 NotificationPublisher notificationPublisher,
                                 DomainEventPublisher eventPublisher,
                                 SessionRepository sessionRepo,
                                 SessionEventRepository eventRepo,
                                 ScenarioService scenarioService,
                                 SessionRepoRepository sessionRepoRepo,
                                 com.devmind.session.repo.TerminalWorkspaceRepository terminalWorkspaceRepo,
                                 SessionEventSaver eventSaver,
                                 SessionProperties props,
                                 ObjectMapper mapper,
                                 ObjectProvider<AgentNodeConnector> connectorProvider,
                                 ObjectProvider<GitIdentityProvider> gitIdentityProvider,
                                 ObjectProvider<RepoGitGateway> repoGitGateway,
                                 RemoteDiffService remoteDiffService,
                                 PlatformTransactionManager txManager,
                                 SessionOutputService outputService,
                                 ObjectProvider<AttachmentContentResolver> attachmentResolverProvider,
                                 ObjectProvider<UsageRecordSink> usageRecordSinkProvider,
                                 WorkspaceFinalizeCore workspaceFinalizeCore,
                                 AuthorizationService authz,
                                 ProjectQueryScope queryScope) {
        this.identityService = identityService;
        this.projectService = projectService;
        this.workItemService = workItemService;
        this.requirementService = requirementService;
        this.worktreeManager = worktreeManager;
        this.workspaceService = workspaceService;
        this.sessionContextService = sessionContextService;
        this.notificationPublisher = notificationPublisher;
        this.eventPublisher = eventPublisher;
        this.sessionRepo = sessionRepo;
        this.eventRepo = eventRepo;
        this.scenarioService = scenarioService;
        this.sessionRepoRepo = sessionRepoRepo;
        this.terminalWorkspaceRepo = terminalWorkspaceRepo;
        this.eventSaver = eventSaver;
        this.props = props;
        this.mapper = mapper;
        this.connectorProvider = connectorProvider;
        this.gitIdentityProvider = gitIdentityProvider;
        this.repoGitGateway = repoGitGateway;
        this.remoteDiffService = remoteDiffService;
        this.txManager = txManager;
        this.outputService = outputService;
        this.attachmentResolverProvider = attachmentResolverProvider;
        this.usageRecordSinkProvider = usageRecordSinkProvider;
        this.workspaceFinalizeCore = workspaceFinalizeCore;
        this.authz = authz;
        this.queryScope = queryScope;
    }

    // ---------------- CAP-108 M2 授权边界（软边界：有可信上下文才 require） ----------------

    /**
     * 软边界 require：HTTP 入口恒有可信上下文（ExecutionContextFilter 装配），有上下文即检查；
     * 无上下文（WS 线程 / 内部异步自动化——flow 自动开发、定时报告、验证回写、one-shot）按系统语义放行。
     * 会话自动化调用方密度高，硬边界会把无上下文内部调用全打成 401。
     */
    private void requireIfContext(String operationId, ResourceTarget target) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require(operationId, target);
        }
    }

    /** 实例级读：按会话实体反查的真实 projectId 判定；无项目会话（fake 模式）跳过。 */
    private void requireSessionRead(SessionEntity ent) {
        if (ent.getProjectId() != null && !ent.getProjectId().isBlank()) {
            requireIfContext("session.read",
                    ResourceTarget.inProject("SESSION", ent.getId(), ent.getProjectId()));
        }
    }

    /** 实例级写：同上；PUBLIC 非成员 403，PRIVATE 非成员 404。 */
    private void requireSessionWrite(SessionEntity ent) {
        if (ent.getProjectId() != null && !ent.getProjectId().isBlank()) {
            requireIfContext("session.write",
                    ResourceTarget.inProject("SESSION", ent.getId(), ent.getProjectId()));
        }
    }

    /** 创建入口：projectId 已由请求/关联反推落定后调用（空 = 无项目会话，跳过）。 */
    private void requireSessionCreate(String projectId) {
        if (projectId != null && !projectId.isBlank()) {
            requireIfContext("session.create", ResourceTarget.project(projectId));
        }
    }

    /** 当前主体可读项目集合：null = 无上下文（不过滤）；空集 = 主体不可解析（宁可空列表，不回退全量）。 */
    private Set<String> readableScopeOrNull() {
        return queryScope == null ? null : queryScope.readableProjectIdsForCurrent();
    }

    private List<SessionEntity> applyScope(List<SessionEntity> entities, Set<String> scope) {
        if (scope == null) {
            return entities;
        }
        return entities.stream()
                .filter(e -> e.getProjectId() != null && scope.contains(e.getProjectId()))
                .toList();
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** CAP-127：会话归属人（个人会话事件通知接收人）；会话不存在返回 null。 */
    private String sessionOwner(String sessionId) {
        return sessionRepo.findById(sessionId).map(SessionEntity::getCreatedBy).orElse(null);
    }

    private final RuntimeListener listener = new RuntimeListener() {
        @Override
        public void onStateChange(String sessionId, SessionState state, SessionEvent stateEvent) {
            // DONE/FAILED 不再走旧通知通道：onExit 发布 session.completed 领域事件，由统一监听器分级路由
            switch (state) {
                // CAP-127：个人会话通知定向到会话归属人（落库 created_by）
                case WAITING_AUTH -> notificationPublisher.publish(NotificationEvent.of(
                        "WAITING_AUTH", sessionId, "会话需要授权", stateEvent.content(), sessionOwner(sessionId)));
                case WAITING_INPUT -> notificationPublisher.publish(NotificationEvent.of(
                        "WAITING_INPUT", sessionId, "会话在等待你的输入", stateEvent.content(), sessionOwner(sessionId)));
                default -> { }
            }
        }

        @Override
        public void onExit(String sessionId, int exitCode, boolean success, String summary) {
            runtimes.remove(sessionId);
            sessionRepo.findById(sessionId).ifPresent(ent -> {
                ent.setStatus((success ? SessionState.DONE : SessionState.FAILED).name());
                ent.setSummary(summary == null || summary.isBlank() ? null : summary);
                ent.setFinishedAt(Instant.now());
                ent.setUpdatedAt(Instant.now());
                sessionRepo.save(ent);
                // 统一事件总线：会话结束广播（CAP-14 流程引擎据此推进需求主流程；通知走 DomainEventNotificationListener）
                eventPublisher.publish(SimpleDomainEvent.of("session.completed", ent.getProjectId(),
                        ent.getWorkItemId(), ent.getCreatedBy(),
                        "会话 " + sessionId + (success ? " 完成" : " 失败")
                                + (ent.getRequirementId() != null ? "（需求 " + ent.getRequirementId() + "）" : ""),
                        "SESSION", sessionId, success));
            });
        }

        /** 回合用量入账：纯 SQL 累加（DB 层原子），失败只告警——账务问题不能打断会话事件流。 */
        @Override
        public void onTurnResult(String sessionId, TurnUsage usage) {
            try {
                sessionRepo.addUsage(sessionId,
                        usage.costUsd() == null ? 0 : usage.costUsd(),
                        usage.inputTokens() == null ? 0 : usage.inputTokens(),
                        usage.outputTokens() == null ? 0 : usage.outputTokens(),
                        usage.cacheReadTokens() == null ? 0 : usage.cacheReadTokens(),
                        usage.cacheCreationTokens() == null ? 0 : usage.cacheCreationTokens(),
                        Instant.now());
                // 逐回合账本（usage 模块装配时）：sink 自吞异常，外层 catch 双保险
                UsageRecordSink sink = usageRecordSinkProvider.getIfAvailable();
                if (sink != null) {
                    sink.record(UsageRecordSink.SOURCE_SESSION, sessionId, usage);
                }
            } catch (Exception e) {
                log.warn("会话用量入账失败: session={} err={}", sessionId, e.getMessage());
            }
        }
    };

    // ---------------- 创建 / 生命周期 ----------------

    public SessionView create(CreateSessionRequest req) {
        // CAP-13 关联约定：workItemId/requirementId 与 projectId 不一致时报错；projectId 空时反推
        WorkItemEntity workItem = null;
        RequirementEntity requirement = null;
        String projectId = req.projectId();
        if (req.workItemId() != null && !req.workItemId().isBlank()) {
            workItem = workItemService.requireById(req.workItemId());
            requirement = requirementService.requireById(workItem.getRequirementId());
            if (req.requirementId() != null && !req.requirementId().isBlank()
                    && !req.requirementId().equals(requirement.getId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "工作单元 " + req.workItemId() + " 不属于需求 " + req.requirementId());
            }
            if (projectId == null || projectId.isBlank()) {
                projectId = workItem.getProjectId();
            } else if (!projectId.equals(workItem.getProjectId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "工作单元 " + req.workItemId() + " 不属于项目 " + projectId);
            }
        } else if (req.requirementId() != null && !req.requirementId().isBlank()) {
            requirement = requirementService.requireById(req.requirementId());
            if (projectId == null || projectId.isBlank()) {
                projectId = requirement.getProjectId();
            } else if (!projectId.equals(requirement.getProjectId())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "需求 " + req.requirementId() + " 不属于项目 " + projectId);
            }
            // CAP-38 FR-06：挂需求的执行会话自动建 DEVELOPMENT 工作单元（[flow:*] 流程会话豁免）
            workItem = autoCreateWorkItem(req, requirement);
        }
        // CAP-108 M2：创建前授权（软边界——HTTP 有上下文必查，内部自动化无上下文放行）
        requireSessionCreate(projectId);
        Project project = resolveProject(projectId);
        // CAP-41：WORKLOG 项目会话——runner 持久工作区（kind:"worklog"），无仓库/分支语义，
        // 同一空间同时仅允许一个 RUNNING 会话（多会话共享同一目录，防写冲突）
        boolean worklog = project != null && ProjectEntity.KIND_WORKLOG.equals(project.kind());
        if (worklog) {
            boolean hasRunning = sessionRepo.findByProjectIdOrderByCreatedAtDesc(project.id()).stream()
                    .anyMatch(s -> SessionState.RUNNING.name().equals(s.getStatus()));
            if (hasRunning) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "该工作日志空间已有进行中的会话（同一空间共享目录，同时只允许一个会话）");
            }
        }
        String id = shortId();
        String baseBranch = worklog ? ""
                : req.baseBranch() != null && !req.baseBranch().isBlank()
                ? req.baseBranch()
                : (project != null ? project.baseBranch() : "");
        ensureCapacity();

        String taskSpec = req.taskSpec();
        // CAP-33：场景解析（templateCode 兼容 = 等同 scenarioCode；PROJECT 场景限本项目）+ 骨架渲染
        SessionScenarioEntity scenario = resolveScenario(req, projectId);
        if (scenario != null) {
            taskSpec = scenarioService.render(scenario, req.taskSpec(), project,
                    requirement != null ? requirement.getTitle() : null);
        }

        // CAP-34 FR-02：取消本机会话——会话必有执行节点；CAP-33：场景预设插在显式与项目默认之间。
        // 显式指定 > 场景预设 > 项目默认 > 平台默认（agent_nodes.is_default），皆无命中直接 409，
        // 不存在本机回落；节点离线由 launch ack 报错，不静默起失败进程。
        // CAP-28 的 agentNodeId="local" 保留值同步废除。
        if ("local".equalsIgnoreCase(req.agentNodeId())) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "CAP-34 起不存在本机会话：agentNodeId=\"local\" 保留值已废除，请指定 runner 节点或留空走默认路由");
        }
        AgentNodeConnector connector = requireConnector();
        List<String> requiredLabels = parseCsv(req.requiredLabels());
        String scenarioNodeId = scenario != null ? scenario.getAgentNodeId() : null;
        String projectDefault = project != null && project.agentNodeId() != null
                && !project.agentNodeId().isBlank() ? project.agentNodeId() : null;
        String agentNodeId = routeAgentNode(req.agentNodeId(), scenarioNodeId, projectDefault,
                platformDefaultNodeId(), requiredLabels, connector, req.requiredLabels());
        // CAP-41：worklog 会话属「必须认识」的新 kind——老 runner 会落入 legacy 兜底目录跑偏，
        // 协议 v5 门控，不足直接 409 提示升级（fail-visible，不静默降级）
        if (worklog && !connector.supports(agentNodeId, AgentProtocol.WORKLOG_KIND)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "节点 runner 版本过低，不支持工作日志空间（需协议 v5+），请升级该节点 runner");
        }

        // CAP-31：会话仓库快照（创建时从 project_repos 拷值，生命周期以快照为准）；
        // 空 = 项目无仓库行（兼容旧单库路径，按 projects 镜像列跑）
        // CAP-41：WORKLOG 项目无仓库语义，跳过快照
        List<SessionRepoEntity> repoRows = worklog ? List.of()
                : resolveRepoSnapshot(project, req, requirement != null ? requirement.getId() : null,
                        id, baseBranch);

        // CAP-51 FR-01/FR-02：需求粒度工作区键与分支（服务端唯一生成点，runner 不推导）——
        // 关联需求 → worktrees/req-<需求id> + feature/req-<需求id>；无需求 repo 会话 →
        // worktrees/sid-<会话id> + feature/<会话id>。键随 launch 帧下发（协议 v10 门控），
        // 分支写进 session_repos 快照（收口/释放/resume 一律读快照，见 FR-11）。
        String requirementIdOfSession = requirement != null ? requirement.getId() : null;
        String workspaceKey = worktreeManager.workspaceKeyFor(requirementIdOfSession, id);
        String sessionBranch = worktreeManager.branchFor(requirementIdOfSession, id);

        // CAP-34：服务端不建 worktree、不做本机知识注入——工作区与上下文物化均在 runner 侧
        // （launch 帧 repos + contextManifest，runner 拉包物化，见 SessionContextService）

        // CAP-33：model/permissionMode 优先级 = 请求显式 > 场景预设 > 全局配置
        String model = firstNonBlank(req.model(), scenario != null ? scenario.getModel() : null,
                props.getModel());
        String pm = firstNonBlank(req.permissionMode(),
                scenario != null ? scenario.getPermissionMode() : null, props.getPermissionMode());

        // CAP-24 FR-03：按会话发起人 + 主库 remoteUrl host 解析提交身份，随进程 env 注入。
        // 异步链路（需求流程分流/编排派发，actor 回退 local）按 WI/需求归属回退真实用户，
        // 否则 createdBy=local 会让身份解析落空、agent 提交署名退化成 runner 机系统 git 配置
        String effectiveActor = resolveSessionActor(workItem, requirement);
        Map<String, String> gitEnv = resolveGitEnv(effectiveActor, project);
        // CAP-33 FR-02：装配上下文包（场景绑定 + 项目自动命中 + 请求追加；知识为场景绑库检索）。
        // 场景绑定的资产失效（DevMindException 404）fail-visible 向上传播；其它装配异常降级
        // 为无上下文启动（沿用知识检索不阻塞会话的语义）
        SessionContextService.Prepared prepared = prepareContext(id, project, scenario, taskSpec,
                req.extraSkillIds(), req.extraDocIds(),
                requirement != null ? requirement.getId() : null,
                SessionContextService.isExecutionSession(taskSpec, req.workItemId()),
                req.attachmentIds());
        RemoteSessionRuntime remoteRt = new RemoteSessionRuntime(id, agentNodeId, connector,
                eventSaver, listener, runtimeSettingsFor(scenario));
        // 先注册再 launch：ack 之后 runner 事件即刻上行，注册晚于 ack 会丢开头事件
        runtimes.put(id, remoteRt);
        // CAP-42：repo 会话固定工作区归属用户名（launch 帧 workspaceOwner；try 内解析后供落库）
        String wsOwner = null;
        // CAP-51：本会话是否真的绑定了一块工作区（repo 会话且归属用户解析成功）——据此落 workspace_key
        boolean workspaceBound = false;
        try {
            // CAP-31：repos=全量快照（含 name，新 runner 多库模式）；repo=首个（主库）保持旧 runner 降级
            // CAP-41：worklog 会话无仓库块，kind="worklog" + worklogOwner=项目归属用户（runner 目录隔离键）
            List<AgentLaunchCommand.RepoSpec> specs = worklog ? List.of()
                    : buildRepoSpecs(project, repoRows, baseBranch, sessionBranch,
                            effectiveActor);
            // CAP-42/CAP-51：repo 会话走工作区——归属用户解析（无登录态按 WI/需求归属人回退链）
            // + 协议门控（带 workspaceKey 需 v10+，缺 key 的存量路径仍是 v7；老 runner 会忽略新字段
            //   把不同需求写进同一 work/ 目录，fail-visible 409，绝不静默下发）
            if (!worklog && !specs.isEmpty()) {
                wsOwner = requireWorkspaceOwner(resolveWorkspaceOwner(workItem, requirement));
                requireWorkspaceProtocol(connector, agentNodeId, workspaceKey);
                // CAP-51 FR-03：需求级互斥预检（服务端视角友好报错，runner 侧 ensureUserWorktree
                // 的分支比对仍是磁盘残留的最终防线）：同需求已有进行中的会话 → 409。
                // 无需求会话不预检——sid- 键天生独占（FR-07）。
                precheckRequirementOccupancy(requirementIdOfSession, null);
                // CAP-115：反向占用预检——目标键已被 OPEN 终端工作区登记（挂接 req- 键场景）→ 409
                precheckTerminalWorkspaceOccupancy(workspaceKey);
                workspaceBound = true;
            }
            // CAP-34 FR-03：上下文包清单随帧下发，runner 凭 manifest 拉包物化
            connector.launch(agentNodeId, new AgentLaunchCommand(
                    id, project != null ? project.id() : null, taskSpec, model, pm, gitEnv,
                    specs.isEmpty() ? null : specs.get(0), worklog ? "worklog" : "session",
                    specs.size() > 1 ? specs : null, prepared != null ? prepared.manifest() : null,
                    null, worklog ? project.ownerId() : null, wsOwner,
                    specs.isEmpty() ? null : workspaceKey));
        } catch (Exception e) {
            runtimes.remove(id);
            if (e instanceof DevMindException de) {
                throw de;
            }
            throw new DevMindException(ErrorCode.CONFLICT, "下发会话到执行节点失败: " + e.getMessage(), e);
        }

        Instant now = Instant.now();
        SessionEntity ent = new SessionEntity();
        ent.setId(id);
        ent.setProjectId(project != null ? project.id() : null);
        ent.setWorkItemId(workItem != null ? workItem.getId() : null);
        ent.setRequirementId(requirement != null ? requirement.getId() : null);
        ent.setTaskSpec(req.taskSpec());
        ent.setBaseBranch(baseBranch);
        ent.setStatus(SessionState.RUNNING.name());
        // CAP-34：新会话恒有执行节点；worktree_path/pid 为本机时代字段，新行恒 null
        ent.setWorktreePath(null);
        ent.setAgentNodeId(agentNodeId);
        ent.setPid(null);
        ent.setModel(model);
        ent.setPermissionMode(pm);
        // 归属落库用 effectiveActor（异步链路回退真实用户，resume 身份解析以此为据）
        ent.setCreatedBy(effectiveActor);
        // CAP-42：固定工作区归属用户名落库（resume 以此为准，不随当前操作者漂移）；
        // repo 会话工作区状态置 OPEN（手动收口后置 FINALIZED）
        ent.setWorkspaceOwner(wsOwner);
        ent.setWorkspaceState(wsOwner != null ? SessionEntity.WORKSPACE_OPEN : null);
        // CAP-51：需求粒度工作区键落库（收口/释放/resume 一律读本列，不再现算；null = 旧布局）
        ent.setWorkspaceKey(workspaceBound ? workspaceKey : null);
        // CAP-33：场景 code 落库（resume 据此重渲染重装配；FR-07 快照在装配后落）
        ent.setScenarioCode(scenario != null ? scenario.getCode() : null);
        ent.setContextManifestJson(prepared != null ? prepared.snapshotJson() : null);
        // CAP-68：创建附带附件落库（resume/TTL 重建按本列重装配，口径与创建一致）
        ent.setAttachmentIds(req.attachmentIds() == null || req.attachmentIds().isEmpty()
                ? null : String.join(",", req.attachmentIds()));
        ent.setCreatedAt(now);
        ent.setUpdatedAt(now);
        sessionRepo.save(ent);
        // CAP-31：仓库快照随会话记录一并落库（resume/清理/远程 diff 读快照，不回查项目现值）
        if (!repoRows.isEmpty()) {
            sessionRepoRepo.saveAll(repoRows);
        }

        notificationPublisher.publish(NotificationEvent.of("SESSION_STARTED", id, "会话已启动",
                preview(taskSpec, 80), effectiveActor));
        // CAP-51 FR-09：需求工作区转「占用中」（归属用户冻结在需求行上，前端工作区卡片读它）
        if (requirement != null && workspaceBound) {
            requirementService.markWorkspaceOpen(requirement.getId(), wsOwner);
        }
        return toView(ent, remoteRt.state());
    }

    /**
     * CAP-38 FR-06：会话直挂需求时自动创建 DEVELOPMENT 工作单元（title=taskSpec 首行截 60 字符，
     * spec=taskSpec），会话改挂新 WI；[flow:*] 流程会话（分析/拆分）豁免——它们直挂需求不算工作单元。
     * 需求终态（ACCEPTANCE/DONE/CANCELLED）拒绝关联新会话；建 WI 触发既有 rollup 推进需求状态。
     * 包可见便于单测（构造全链路 create 成本过高）。
     */
    WorkItemEntity autoCreateWorkItem(CreateSessionRequest req, RequirementEntity requirement) {
        String spec = req.taskSpec();
        if (spec == null || spec.startsWith("[flow:")) {
            return null;
        }
        String status = requirement.getStatus();
        if (RequirementEntity.STATUS_ACCEPTANCE.equals(status)
                || RequirementEntity.STATUS_DONE.equals(status)
                || RequirementEntity.STATUS_CANCELLED.equals(status)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "需求已 " + status + "（验收/完结），不能关联新会话创建工作单元");
        }
        String firstLine = spec.lines().map(String::trim).filter(l -> !l.isEmpty())
                .findFirst().orElse("");
        String title = firstLine.isEmpty() ? "执行 - " + requirement.getTitle()
                : (firstLine.length() > 60 ? firstLine.substring(0, 60) : firstLine);
        // CAP-108 M1：非 HTTP 线程起会话时以系统任务身份建 WI（work_item.create 硬边界）
        WorkItemView view = ExecutionContextHolder.withSystemIfAbsent("session-autocreate-wi",
                () -> workItemService.create(requirement.getProjectId(), requirement.getId(),
                        new WorkItemRequest(WorkItemEntity.TYPE_DEVELOPMENT, title, spec, null, null, null)));
        log.info("会话关联需求自动建工作单元: req={} wi={} title={}", requirement.getId(), view.id(), title);
        return workItemService.requireById(view.id());
    }

    public List<SessionView> list(String status, String projectId, String workItemId, String requirementId) {
        return list(status, projectId, workItemId, requirementId, null);
    }

    public List<SessionView> list(String status, String projectId, String workItemId, String requirementId,
                                  String keyword) {
        return list(status, projectId, workItemId, requirementId, keyword, null);
    }

    /**
     * CAP-110：statuses（多状态集合）服务于全局活跃会话页。非空且未指定工作单元/需求时优先生效
     * （压过单值 status）：指定项目走项目清单内存过滤，否则带关键字走 search(null, kw) 内存过滤，
     * 否则直接 findByStatusInOrderByCreatedAtDesc。
     */
    public List<SessionView> list(String status, String projectId, String workItemId, String requirementId,
                                  String keyword, List<String> statuses) {
        // CAP-108 M2：显式项目 → 404 语义 require；全局分支 → 可读范围集合过滤（null=无上下文不过滤）
        Set<String> scope = readableScopeOrNull();
        if (!isBlank(projectId)) {
            requireIfContext("session.read", ResourceTarget.project(projectId));
        }
        List<SessionEntity> entities;
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim();
        List<String> sts = statuses == null ? List.of()
                : statuses.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        boolean noLineFilter = (workItemId == null || workItemId.isBlank())
                && (requirementId == null || requirementId.isBlank());
        if (!sts.isEmpty() && noLineFilter) {
            if (projectId != null && !projectId.isBlank()) {
                entities = filterStatus(sessionRepo.findByProjectIdOrderByCreatedAtDesc(projectId), sts);
                if (kw != null) {
                    entities = filterKeyword(entities, kw);
                }
            } else if (kw != null) {
                entities = filterStatus(sessionRepo.search(null, kw), sts);
            } else {
                entities = sessionRepo.findByStatusInOrderByCreatedAtDesc(sts);
            }
        } else if (kw != null) {
            // 关键字优先走服务端 LIKE（列表字段已截断，前端本地搜会漏）；工作单元/需求分支集合小，内存过滤
            if (workItemId != null && !workItemId.isBlank()) {
                entities = filterKeyword(sessionRepo.findByWorkItemIdOrderByCreatedAtDesc(workItemId), kw);
            } else if (requirementId != null && !requirementId.isBlank()) {
                entities = filterKeyword(sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId), kw);
            } else {
                entities = sessionRepo.search(projectId == null || projectId.isBlank() ? null : projectId, kw);
            }
        } else if (workItemId != null && !workItemId.isBlank()) {
            entities = sessionRepo.findByWorkItemIdOrderByCreatedAtDesc(workItemId);
        } else if (requirementId != null && !requirementId.isBlank()) {
            entities = sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId);
        } else if (projectId != null && !projectId.isBlank()) {
            entities = sessionRepo.findByProjectIdOrderByCreatedAtDesc(projectId);
        } else if (status != null && !status.isBlank()) {
            entities = sessionRepo.findByStatusOrderByCreatedAtDesc(status);
        } else {
            entities = new ArrayList<>(sessionRepo.findAll());
            entities.sort(Comparator.comparing(SessionEntity::getCreatedAt).reversed());
        }
        return toViews(applyScope(entities, scope));
    }

    /**
     * REQ-23：列表分页加载（GET /api/sessions）。只取 createdAt desc 的一页（[offset, offset+limit) 窗口，
     * 头部查询 [0, off+size+1] 多取一行判 hasMore，避免 count 查询；数据量百/千级，远好于原全量加载）。
     *
     * <p><b>活跃恒在</b>（R1）：无 keyword 时，scope 内的活跃会话（RUNNING/WAITING_INPUT/WAITING_AUTH）
     * 不受 limit 约束，恒与当页窗口按 id 去重合并（活跃在前）——较老但仍在运行的会话不会被「最近 N 条」
     * 窗口挤出轮询视野。带 keyword 时是显式搜索意图，直接对搜索结果分页、不做合并。</p>
     *
     * <p>status 过滤能下推 SQL 的分支（project/status 维度）走派生查询；workItem/requirement 维度
     * 沿用既有全量查询的语义在窗口内内存过滤（offset 基于未过滤行推进，跨页完整覆盖、不重复）。</p>
     *
     * <p>CAP-110：statuses 非空且未指定工作单元/需求时优先（压过单值 status），供全局活跃会话页
     * 跨项目多状态过滤；该分支集合小，与 {@link #list} 同语义全量命中后手工分页。</p>
     *
     * <p>原 {@link #list} 全量签名保留（SessionTools/finalize 预检等内部调用，R7）。</p>
     */
    public SessionPageView listPage(String status, String projectId, String workItemId, String requirementId,
                                    String keyword, int limit, int offset) {
        return listPage(status, projectId, workItemId, requirementId, keyword, null, limit, offset);
    }

    /** 见 {@link #listPage(String, String, String, String, String, int, int)}；statuses 见上（CAP-110）。 */
    public SessionPageView listPage(String status, String projectId, String workItemId, String requirementId,
                                    String keyword, List<String> statuses, int limit, int offset) {
        int size = Math.max(1, limit);
        int off = Math.max(0, offset);
        String kw = keyword == null || keyword.isBlank() ? null : keyword.trim();
        String st = status == null || status.isBlank() ? null : status;
        List<String> sts = statuses == null ? List.of()
                : statuses.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();

        // CAP-108 M2：显式项目 → 404 语义 require；全局列表（无 projectId）且有可读范围时
        // 走全量过滤 + 手工分页（list 内部已套 applyScope；SQL 分页先取后滤会漏行/错 hasMore）。
        Set<String> scope = readableScopeOrNull();
        if (!isBlank(projectId)) {
            requireIfContext("session.read", ResourceTarget.project(projectId));
        } else if (scope != null) {
            return scopedGlobalPage(st, workItemId, requirementId, kw, sts, off, size);
        }

        if (!sts.isEmpty() && (workItemId == null || workItemId.isBlank())
                && (requirementId == null || requirementId.isBlank())) {
            // CAP-110 全局活跃会话页：statuses 多状态过滤（优先于单值 status），命中集合小，手工分页
            List<SessionEntity> hits;
            if (projectId != null && !projectId.isBlank()) {
                hits = filterStatus(sessionRepo.findByProjectIdOrderByCreatedAtDesc(projectId), sts);
                if (kw != null) {
                    hits = filterKeyword(hits, kw);
                }
            } else if (kw != null) {
                hits = filterStatus(sessionRepo.search(null, kw), sts);
            } else {
                hits = sessionRepo.findByStatusInOrderByCreatedAtDesc(sts);
            }
            boolean hasMore = hits.size() > off + size;
            return new SessionPageView(toViews(hits.stream().skip(off).limit(size).toList()), hasMore);
        }

        boolean statusInMemory; // status 条件未能下推到 SQL 的分支（窗口内内存过滤）
        List<SessionEntity> fetched;
        if (kw != null) {
            // 关键词搜索不做活跃合并；工作单元/需求分支集合小，沿用 list(...) 的全量+内存过滤后手工分页
            if (workItemId != null && !workItemId.isBlank()) {
                return keywordPage(filterKeyword(sessionRepo.findByWorkItemIdOrderByCreatedAtDesc(workItemId), kw),
                        st, off, size);
            }
            if (requirementId != null && !requirementId.isBlank()) {
                return keywordPage(filterKeyword(sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId), kw),
                        st, off, size);
            }
            fetched = sessionRepo.search(projectId == null || projectId.isBlank() ? null : projectId, kw,
                    PageRequest.of(0, off + size + 1));
            statusInMemory = true;
        } else if (workItemId != null && !workItemId.isBlank()) {
            fetched = sessionRepo.findByWorkItemIdOrderByCreatedAtDesc(workItemId, PageRequest.of(0, off + size + 1));
            statusInMemory = true;
        } else if (requirementId != null && !requirementId.isBlank()) {
            fetched = sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId, PageRequest.of(0, off + size + 1));
            statusInMemory = true;
        } else if (projectId != null && !projectId.isBlank()) {
            fetched = st != null
                    ? sessionRepo.findByProjectIdAndStatusOrderByCreatedAtDesc(projectId, st,
                            PageRequest.of(0, off + size + 1))
                    : sessionRepo.findByProjectIdOrderByCreatedAtDesc(projectId, PageRequest.of(0, off + size + 1));
            statusInMemory = false;
        } else if (st != null) {
            fetched = sessionRepo.findByStatusOrderByCreatedAtDesc(st, PageRequest.of(0, off + size + 1));
            statusInMemory = false;
        } else {
            fetched = sessionRepo.findAll(PageRequest.of(0, off + size + 1,
                    Sort.by(Sort.Direction.DESC, "createdAt"))).getContent();
            statusInMemory = false;
        }

        // hasMore 基于未过滤的头部查询行数：窗口之后还有更早数据即 true
        boolean hasMore = fetched.size() > off + size;
        List<SessionEntity> window = fetched.stream().skip(off).limit(size).toList();
        if (statusInMemory && st != null) {
            window = window.stream().filter(e -> st.equals(e.getStatus())).toList();
        }

        List<SessionEntity> items = window;
        if (kw == null) {
            // 活跃合并：scope 内活跃会话恒在（status 过滤显式给定时活跃也受限于该状态），按 id 去重，活跃在前
            Set<String> seen = new HashSet<>();
            List<SessionEntity> merged = new ArrayList<>();
            for (SessionEntity e : sessionRepo.findByStatusInOrderByCreatedAtDesc(ACTIVE_LIST_STATUSES)) {
                if (!inListScope(e, projectId, workItemId, requirementId)) continue;
                if (st != null && !st.equals(e.getStatus())) continue;
                if (seen.add(e.getId())) merged.add(e);
            }
            for (SessionEntity e : window) {
                if (seen.add(e.getId())) merged.add(e);
            }
            items = merged;
        }
        return new SessionPageView(toViews(items), hasMore);
    }

    /**
     * CAP-108 M2 全局列表的可读范围路径：范围集合非 null（有上下文）时 SQL 分页无法先取后滤
     * （窗口会漏掉被过滤掉的行、hasMore 失真），改为全量查询 → {@link #list} 内部套范围过滤 →
     * 手工分页。活跃恒在语义保持：无 keyword 时活跃会话提到窗口前并按 id 去重。
     */
    private SessionPageView scopedGlobalPage(String st, String workItemId, String requirementId, String kw,
                                             List<String> sts, int off, int size) {
        List<SessionView> all = list(st, null, workItemId, requirementId, kw, sts);
        // list 的 kw/工作单元/需求分支不下推单值 status（同 listPage 的 statusInMemory 语义），此处补内存过滤；
        // statuses 分支（noLineFilter）优先压过单值 status，与原 listPage 一致不补
        boolean stsBranch = !sts.isEmpty() && isBlank(workItemId) && isBlank(requirementId);
        if (st != null && !stsBranch && !(kw == null && isBlank(workItemId) && isBlank(requirementId))) {
            all = all.stream().filter(v -> st.equals(v.status())).toList();
        }
        List<SessionView> items;
        if (kw == null) {
            Set<String> seen = new HashSet<>();
            List<SessionView> merged = new ArrayList<>();
            for (SessionView v : all) {
                if (ACTIVE_LIST_STATUSES.contains(v.status())
                        && (st == null || st.equals(v.status()))
                        && inListScopeView(v, workItemId, requirementId)
                        && seen.add(v.id())) {
                    merged.add(v);
                }
            }
            for (SessionView v : all.stream().skip(off).limit(size).toList()) {
                if (seen.add(v.id())) {
                    merged.add(v);
                }
            }
            items = merged;
        } else {
            items = all.stream().skip(off).limit(size).toList();
        }
        boolean hasMore = all.size() > off + size;
        return new SessionPageView(items, hasMore);
    }

    /** 视图版列表 scope 判定（scopedGlobalPage 活跃合并用，镜像 {@link #inListScope}） */
    private static boolean inListScopeView(SessionView v, String workItemId, String requirementId) {
        if (workItemId != null && !workItemId.isBlank() && !workItemId.equals(v.workItemId())) return false;
        return requirementId == null || requirementId.isBlank() || requirementId.equals(v.requirementId());
    }

    /** 关键词 + 工作单元/需求分支：集合小，全量命中后 status 内存过滤再手工分页（与 list(...) 同语义） */
    private SessionPageView keywordPage(List<SessionEntity> hits, String status, int off, int size) {
        List<SessionEntity> filtered = hits;
        if (status != null) {
            filtered = hits.stream().filter(e -> status.equals(e.getStatus())).toList();
        }
        boolean hasMore = filtered.size() > off + size;
        return new SessionPageView(toViews(filtered.stream().skip(off).limit(size).toList()), hasMore);
    }

    /** 活跃会话是否落在当前列表 scope 内（workItem/requirement/project 均以非空参数为准） */
    private static boolean inListScope(SessionEntity e, String projectId, String workItemId, String requirementId) {
        if (workItemId != null && !workItemId.isBlank() && !workItemId.equals(e.getWorkItemId())) return false;
        if (requirementId != null && !requirementId.isBlank() && !requirementId.equals(e.getRequirementId())) return false;
        return projectId == null || projectId.isBlank() || projectId.equals(e.getProjectId());
    }

    /** 实体批量转视图：repo 名一次批量取（逐会话单查在几百个会话时是 N+1 次往返，列表轮询 3s 一次放大明显） */
    private List<SessionView> toViews(List<SessionEntity> entities) {
        Map<String, List<String>> namesBySession = new HashMap<>();
        if (!entities.isEmpty()) {
            List<String> ids = entities.stream().map(SessionEntity::getId).toList();
            for (SessionRepoEntity r : sessionRepoRepo.findBySessionIdInOrderBySortOrderAscIdAsc(ids)) {
                namesBySession.computeIfAbsent(r.getSessionId(), k -> new ArrayList<>()).add(r.getName());
            }
        }
        return entities.stream()
                .map(e -> toView(e, liveState(e), namesBySession.getOrDefault(e.getId(), List.of())))
                .toList();
    }

    private List<SessionEntity> filterStatus(List<SessionEntity> entities, List<String> statuses) {
        return entities.stream().filter(e -> statuses.contains(e.getStatus())).toList();
    }

    private List<SessionEntity> filterKeyword(List<SessionEntity> entities, String kw) {
        String k = kw.toLowerCase();
        return entities.stream()
                .filter(e -> e.getId().toLowerCase().contains(k)
                        || (e.getTaskSpec() != null && e.getTaskSpec().toLowerCase().contains(k))
                        || (e.getSummary() != null && e.getSummary().toLowerCase().contains(k)))
                .toList();
    }

    public SessionView get(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        return toView(ent, liveState(ent));
    }

    /**
     * 补拉 seq &gt; afterSeq 的事件（升序返回，前端按 seq 追加）。
     *
     * <p>CAP-50：由「取全量」改为「取最近 limit 条」——倒序取页再反转，与 chat 侧的
     * {@code ChatEventRepository} 同一手法。调用方是会话页在每次终态切换时的补拉
     * （{@code ChatPanel}，仅在该会话已不活跃时），而流式增量让单会话事件数涨十几倍，
     * 从头取会把内存与延迟都拖垮。</p>
     */
    public List<SessionEvent> events(String id, long afterSeq, int limit) {
        return events(id, afterSeq, limit, Long.MAX_VALUE);
    }

    /**
     * 带下界的翻页变体：seq &lt; beforeSeq 的最近一页。前端长会话首屏只取最近一页、
     * 「加载更早」再向前翻，避免内容多的会话一次性拉全量。
     */
    public List<SessionEvent> events(String id, long afterSeq, int limit, long beforeSeq) {
        return events(id, afterSeq, limit, beforeSeq, 0);
    }

    /**
     * payloadMax&gt;0 时截断 tool_use/tool_result 的大字段为预览（{@code previewTruncated} 标记），
     * 全文走 {@link #event(String, long)}——历史首屏一页的大头就是这两类 payload。
     */
    public List<SessionEvent> events(String id, long afterSeq, int limit, long beforeSeq, int payloadMax) {
        requireSessionRead(requireEntity(id));
        int size = limit <= 0 ? DEFAULT_EVENT_LIMIT : Math.min(limit, MAX_EVENT_LIMIT);
        List<SessionEventEntity> rows = eventRepo.findBySessionIdAndSeqLessThanAndSeqGreaterThanOrderBySeqDesc(
                id, beforeSeq, afterSeq, PageRequest.of(0, size));
        List<SessionEvent> out = new ArrayList<>(rows.size());
        for (int i = rows.size() - 1; i >= 0; i--) {
            out.add(toEvent(rows.get(i)));
        }
        return SessionEventPreview.truncate(out, payloadMax);
    }

    /** 单条事件全文（预览截断的补取通道） */
    public SessionEvent event(String id, long seq) {
        requireSessionRead(requireEntity(id));
        return eventRepo.findBySessionIdAndSeq(id, seq)
                .map(this::toEvent)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "事件不存在: " + id + "#" + seq));
    }

    @SuppressWarnings("unchecked")
    private SessionEvent toEvent(SessionEventEntity e) {
        Map<String, Object> payload = Map.of();
        if (e.getPayload() != null && !e.getPayload().isBlank()) {
            try {
                payload = mapper.readValue(e.getPayload(), Map.class);
            } catch (Exception ex) {
                log.warn("payload 反序列化失败: session={} seq={} err={}", e.getSessionId(), e.getSeq(), ex.getMessage());
            }
        }
        return SessionEvent.of(e.getSeq(), e.getType(), e.getContent(), e.getSource(),
                e.getCreatedAt().toEpochMilli(), payload);
    }

    /**
     * 重建的远程运行时回填 DB 历史（seq 续接最大值 + 回放窗口补最近一段）——reattach/resume
     * 共用。不补的后果：活动态会话 WS snapshot 只回放内存环形缓冲，重启/恢复后页面只剩
     * 一条"节点已重连"，且新事件 seq 从 1 重编与存量撞号。回填失败不阻塞主链路。
     */
    private void restoreRuntimeHistory(String id, RemoteSessionRuntime rt) {
        try {
            rt.restoreFromHistory(events(id, -1, props.toRuntimeSettings().ringBuffer()));
        } catch (Exception e) {
            log.warn("回填会话历史失败(不阻塞): session={} err={}", id, e.getMessage());
        }
    }

    // ---------------- 交互 ----------------

    public void input(String id, String text) {
        input(id, text, null, null);
    }

    /**
     * CAP-68：注入用户输入（可带图片/文件附件）。附件经 AttachmentContentResolver 解析为
     * base64 下发 runner：图片走 images 帧直读（image block）；文件随 input 帧 files 字段
     * 由 runner 落盘工作区 {@code .devmind/incoming/}，agent 用 Read 自取。
     */
    public void input(String id, String text, List<AttachmentRef> images, List<AttachmentRef> files) {
        if (files != null && files.size() > MAX_INPUT_FILES) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "单条消息文件附件最多 " + MAX_INPUT_FILES + " 个（收到 " + files.size() + " 个）");
        }
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.injectInput(text, resolveImages(images), resolveFiles(files));
    }

    /** 附件引用 → InputImage（base64）；解析失败一律报错，不静默丢图（用户需要知道 claude 没看到图）。 */
    private List<InputImage> resolveImages(List<AttachmentRef> images) {
        if (images == null || images.isEmpty()) {
            return List.of();
        }
        AttachmentContentResolver resolver = attachmentResolverProvider.getIfAvailable();
        if (resolver == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "附件模块未装配，无法发送图片");
        }
        List<InputImage> out = new ArrayList<>();
        for (AttachmentRef ref : images) {
            if (ref == null || ref.attachmentId() == null || ref.attachmentId().isBlank()) {
                continue;
            }
            AttachmentContentResolver.ResolvedAttachment resolved = resolver.resolve(ref.attachmentId())
                    .orElseThrow(() -> new DevMindException(ErrorCode.BAD_REQUEST,
                            "图片附件不存在或不是图片类型: " + ref.attachmentId()));
            out.add(new InputImage(ref.attachmentId(), ref.name(), resolved.contentType(),
                    Base64.getEncoder().encodeToString(resolved.bytes())));
        }
        return out;
    }

    /** CAP-68：附件引用 → InputFile（base64，不限 mime）；解析失败一律报错，不静默丢文件。 */
    private List<InputFile> resolveFiles(List<AttachmentRef> files) {
        if (files == null || files.isEmpty()) {
            return List.of();
        }
        AttachmentContentResolver resolver = attachmentResolverProvider.getIfAvailable();
        if (resolver == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "附件模块未装配，无法发送文件附件");
        }
        List<InputFile> out = new ArrayList<>();
        for (AttachmentRef ref : files) {
            if (ref == null || ref.attachmentId() == null || ref.attachmentId().isBlank()) {
                continue;
            }
            AttachmentContentResolver.ResolvedAttachment resolved = resolver.resolveAny(ref.attachmentId())
                    .orElseThrow(() -> new DevMindException(ErrorCode.BAD_REQUEST,
                            "文件附件不存在: " + ref.attachmentId()));
            out.add(new InputFile(ref.attachmentId(), ref.name(), resolved.contentType(),
                    Base64.getEncoder().encodeToString(resolved.bytes())));
        }
        return out;
    }

    public void authorize(String id, boolean accepted, String scope, String requestId) {
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.authorize(requestId, accepted, scope);
    }

    public SessionView suspend(String id) {
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.suspend();
        updateStatus(id, SessionState.SUSPENDED, null);
        return get(id);
    }

    public SessionView resume(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        SessionState cur = SessionState.valueOf(ent.getStatus());
        if (cur.isActive()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话正在运行中，无需恢复");
        }
        // 终态恢复依赖 claude --resume 续接对话历史；无 CLI 会话记录的历史数据只能全新开始，不允许
        if (cur != SessionState.SUSPENDED
                && (ent.getCliSessionId() == null || ent.getCliSessionId().isBlank())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "该会话缺少 CLI 会话记录（历史数据），无法继续对话");
        }
        // release 已删除 worktree 和本地分支，未推送内容不可恢复；不能把新建目录冒充原现场。
        if (SessionEntity.WORKSPACE_RELEASED.equals(ent.getWorkspaceState())) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "工作区已清理，原工作区内容已删除，无法继续对话；请新建会话");
        }
        runtimes.remove(id);
        // 恢复用创建时持久化的权限模式（老记录无值回退全局默认）
        String pm = ent.getPermissionMode() != null && !ent.getPermissionMode().isBlank()
                ? ent.getPermissionMode() : props.getPermissionMode();

        // CAP-34 FR-02：历史本机会话（agent_node_id IS NULL）不可恢复——本机执行路径已下线
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "历史本机会话（无执行节点）不可恢复，请新建会话");
        }
        // CAP-21 远程会话恢复：重新向节点下发 launch（workdir 仍由 runner 项目路径映射解析）
        if (ent.getAgentNodeId() != null && !ent.getAgentNodeId().isBlank()) {
            AgentNodeConnector connector = requireConnector();
            // 场景解析提前到 runtime 构造之前：FR-08 自动结束预设要进 RuntimeSettings
            // （下方重渲染重装配复用同一引用，不重复查）
            SessionScenarioEntity scenario = resumeScenario(ent);
            RemoteSessionRuntime rt = new RemoteSessionRuntime(id, ent.getAgentNodeId(), connector,
                    eventSaver, listener, runtimeSettingsFor(scenario));
            restoreRuntimeHistory(id, rt);
            runtimes.put(id, rt);
            SessionContextService.Prepared prepared = null;
            try {
                Project proj = resolveProject(ent.getProjectId());
                // CAP-41：WORKLOG 项目 resume 同样走 worklog 持久工作区（无仓库快照/分支），
                // 协议 v5 门控与创建一致（老 runner 不派发，fail-visible）
                boolean worklog = proj != null && ProjectEntity.KIND_WORKLOG.equals(proj.kind());
                if (worklog && !connector.supports(ent.getAgentNodeId(), AgentProtocol.WORKLOG_KIND)) {
                    throw new DevMindException(ErrorCode.CONFLICT,
                            "节点 runner 版本过低，不支持工作日志空间（需协议 v5+），请升级该节点 runner");
                }
                // CAP-31：从快照重建远程工作区描述（仓库可能已改名/改 URL，会话以创建时为准）
                List<AgentLaunchCommand.RepoSpec> specs = worklog ? List.of()
                        : buildRepoSpecs(proj,
                                sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(id), ent.getBaseBranch(),
                                worktreeManager.branchFor(ent.getRequirementId(), id), ent.getCreatedBy());
                // CAP-42/CAP-51：repo 会话工作区——归属用户取落库 workspaceOwner（旧会话回退 createdBy，
                // 新缓存经 origin/<branch> 挂回已 push 分支不丢提交）；工作区键取落库快照
                // （null = 存量旧布局 work/，不推导——推导会指到不存在的 worktrees/<key>，见 FR-11）
                String wsOwner = null;
                if (!worklog && !specs.isEmpty()) {
                    wsOwner = requireWorkspaceOwner(ent.getWorkspaceOwner() != null
                            && !ent.getWorkspaceOwner().isBlank()
                            ? ent.getWorkspaceOwner() : ent.getCreatedBy());
                    requireWorkspaceProtocol(connector, ent.getAgentNodeId(), ent.getWorkspaceKey());
                    // CAP-51 FR-03：需求级互斥预检——resume 自身要排除（被 resume 的会话本来就是
                    // 该需求的占用方，不排除必自撞），同需求另有进行中会话才 409
                    precheckRequirementOccupancy(ent.getRequirementId(), ent.getId());
                }
                // CAP-33：resume 按落库 scenarioCode 重渲染重装配（修复此前用未渲染原文重装配的
                // 偏差；场景已删降级按原文；③层请求追加为创建时一次性，resume 不重放）；
                // resume = 重新检索（命中条目的 hitCount 再累计一次，与创建同语义）
                String renderedTask = scenario != null
                        ? scenarioService.render(scenario, ent.getTaskSpec(), proj, requirementTitleOf(ent))
                        : ent.getTaskSpec();
                prepared = prepareContext(id, proj, scenario, renderedTask, null, null,
                        ent.getRequirementId(),
                        SessionContextService.isExecutionSession(ent.getTaskSpec(), ent.getWorkItemId()),
                        parseCsv(ent.getAttachmentIds()));
                connector.launch(ent.getAgentNodeId(), new AgentLaunchCommand(
                        id, ent.getProjectId(), renderedTask, ent.getModel(),
                        pm,
                        resolveGitEnv(ent.getCreatedBy(), proj),
                        specs.isEmpty() ? null : specs.get(0), worklog ? "worklog" : "session",
                        specs.size() > 1 ? specs : null,
                        prepared != null ? prepared.manifest() : null,
                        ent.getCliSessionId(), worklog ? proj.ownerId() : null, wsOwner,
                        specs.isEmpty() ? null : ent.getWorkspaceKey()));
                // CAP-51：收口后 resume 继续开发 → 需求工作区重新置「占用中」（M2 卡片状态不回退）
                if (!specs.isEmpty() && ent.getRequirementId() != null
                        && ent.getWorkspaceKey() != null && !ent.getWorkspaceKey().isBlank()) {
                    requirementService.markWorkspaceOpen(ent.getRequirementId(), wsOwner);
                }
            } catch (Exception e) {
                runtimes.remove(id);
                if (e instanceof DevMindException de) {
                    throw de;
                }
                throw new DevMindException(ErrorCode.CONFLICT, "恢复远程会话失败: " + e.getMessage(), e);
            }
            ent.setStatus(SessionState.RUNNING.name());
            // CAP-51 收口后 resume：会话行同步 reopen（配套上方需求行 markWorkspaceOpen）——
            // 不重置则需求级收口找不到 OPEN 会话、会话级收口撞「已收口」，
            // 继续对话产出的新改动两个收口入口都 409 合不进基线
            if (SessionEntity.WORKSPACE_FINALIZED.equals(ent.getWorkspaceState())) {
                ent.setWorkspaceState(SessionEntity.WORKSPACE_OPEN);
            }
            ent.setContextManifestJson(prepared != null ? prepared.snapshotJson() : null);
            ent.setFinishedAt(null);
            ent.setUpdatedAt(Instant.now());
            sessionRepo.save(ent);
            return toView(ent, rt.state());
        }
        // 上方已拒绝 NULL 节点历史会话，编译器不可知，此处不可达
        throw new DevMindException(ErrorCode.CONFLICT, "历史本机会话（无执行节点）不可恢复，请新建会话");
    }

    public SessionView kill(String id) {
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.kill();
        updateStatus(id, SessionState.TERMINATED, "已手动终止");
        return get(id);
    }

    /** 优雅结束：关 stdin，claude 读完后自然退出 → DONE/FAILED。 */
    public void finish(String id) {
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.finish();
    }

    /**
     * 优雅结束（自定义兜底强杀宽限）：one-shot 调用方按自身超时预算传宽限，
     * 避免默认 20s 把大提示词回合强杀成 FAILED。
     */
    public void finish(String id, long drainSeconds) {
        requireSessionWrite(requireEntity(id));
        SessionHandle rt = requireRuntime(id);
        rt.finish(drainSeconds);
    }

    /**
     * CAP-42 手动收口（页面触发，<b>禁 @Transactional</b>——内含 WS 阻塞等 ack）：
     * 校验（归属/状态/协议版本）→ 按 session_repos 快照重建 specs → 下发 workspace_finalize
     * 帧阻塞等 ack（runner 逐库合并基线+push）→ 成功落 FINALIZED。
     * 失败（冲突/脏工作区/push 失败）透传 runner 脱敏错误，工作区保留可重试。
     *
     * <p>CAP-51 FR-04：有关联需求的会话转发到需求级语义（同一条 {@link #doFinalizeWorkspace}，
     * 成功同时把需求工作区置 FINALIZED）——收口从「会话级动作」上移为「需求级动作」，
     * 本端点保留给无需求会话（存量前端/脚本平滑过渡）。</p>
     */
    public FinalizeResult finalizeWorkspace(String id, boolean discardChanges,
                                            boolean deleteRemoteBranch) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        // 归属校验：创建人本人或 admin（仿 ChatManagerService 模式；固定工作区按创建者归属）
        String actor = identityService.currentActor();
        if (ent.getCreatedBy() != null && !ent.getCreatedBy().equals(actor) && !isAdmin()) {
            throw new DevMindException(ErrorCode.FORBIDDEN, "只有会话创建者或管理员可以收口工作区");
        }
        if (ent.getWorkspaceState() == null || ent.getWorkspaceState().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "该会话无固定工作区（旧布局或非代码会话），无需收口");
        }
        if (SessionEntity.WORKSPACE_FINALIZED.equals(ent.getWorkspaceState())) {
            throw new DevMindException(ErrorCode.CONFLICT, "工作区已收口，无需重复操作");
        }
        if (SessionEntity.WORKSPACE_RELEASED.equals(ent.getWorkspaceState())) {
            throw new DevMindException(ErrorCode.CONFLICT, "工作区已清理（丢弃未合并），无可收口内容");
        }
        return doFinalizeWorkspace(ent, discardChanges, deleteRemoteBranch);
    }

    /**
     * CAP-51 FR-04 需求级收口（前端主入口，挂在需求详情页）：
     * 取该需求最近的 workspace OPEN 会话 → 按其 session_repos 快照收口（合并需求分支到基线 + push，
     * <b>保留</b>工作树与分支，runner 侧收口后 ff 前进到新基线）；成功后需求与同需求全部 OPEN 会话行
     * 置 FINALIZED。无 OPEN 会话（未开工作区或已收口）→ 409；节点离线/老 runner → 409（不静默成功）。
     */
    public FinalizeResult finalizeRequirementWorkspace(String projectId, String requirementId,
                                                      boolean discardChanges,
                                                      boolean deleteRemoteBranch) {
        requireIfContext("session.write", ResourceTarget.project(projectId));
        RequirementEntity req = requirementService.requireEntity(projectId, requirementId);
        // 归属校验（FR-04）：需求创建者/负责人或 admin
        String actor = identityService.currentActor();
        boolean owner = actor != null && (actor.equals(req.getCreatedBy()) || actor.equals(req.getOwnerId()));
        if (!owner && !isAdmin()) {
            throw new DevMindException(ErrorCode.FORBIDDEN, "只有需求创建者/负责人或管理员可以收口该需求工作区");
        }
        SessionEntity target = sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId).stream()
                .filter(s -> SessionEntity.WORKSPACE_OPEN.equals(s.getWorkspaceState()))
                .filter(s -> s.getAgentNodeId() != null && !s.getAgentNodeId().isBlank())
                .findFirst()
                .orElseThrow(() -> new DevMindException(ErrorCode.CONFLICT,
                        "该需求工作区未开启或已收口"));
        return doFinalizeWorkspace(target, discardChanges, deleteRemoteBranch);
    }

    /**
     * 收口本体（会话级/需求级共用）：状态与节点校验 → 快照重建 specs → 阻塞等 ack → 落库。
     *
     * <p>CAP-51：带落库 {@code workspace_key} 的会话走 v10 门控 + 带 key 的 finalize 重载
     * （runner 定位 {@code worktrees/<key>}，且收口后<b>保留</b>工作树——需求后续会话接着用）；
     * key 为空 = 存量 CAP-42 会话，仍是 v7 + 旧布局 {@code work/} 语义（FR-11）。</p>
     */
    private FinalizeResult doFinalizeWorkspace(SessionEntity ent, boolean discardChanges,
                                               boolean deleteRemoteBranch) {
        String id = ent.getId();
        if (SessionState.valueOf(ent.getStatus()).isActive() || runtimes.containsKey(id)) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话仍在运行中，请先结束会话再收口");
        }
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "历史本机会话（无执行节点）不可收口");
        }
        Project proj = resolveProject(ent.getProjectId());
        List<AgentLaunchCommand.RepoSpec> specs = buildRepoSpecs(proj,
                sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(id), ent.getBaseBranch(),
                worktreeManager.branchFor(ent.getRequirementId(), id), ent.getCreatedBy());
        if (specs.isEmpty()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无仓库快照，无法收口（非代码会话）");
        }
        String wsOwner = requireWorkspaceOwner(ent.getWorkspaceOwner() != null
                && !ent.getWorkspaceOwner().isBlank() ? ent.getWorkspaceOwner() : ent.getCreatedBy());
        // CAP-24 FR-06：收口 merge 提交署名 = 操作者绑定身份（null = 帧不带身份字段，
        // runner 回退内置 devmind 署名；老 runner 忽略字段同样回退，双向兼容）
        GitAuthor operator = resolveGitAuthor(identityService.currentActor(), proj);
        // CAP-115 M3：协议门控 + 帧下发 + 失败 409 统一收敛到 WorkspaceFinalizeCore
        FinalizeResult result = workspaceFinalizeCore.finalize(ent.getAgentNodeId(), id,
                ent.getProjectId(), ent.getWorkspaceKey(), wsOwner, specs, operator,
                discardChanges, deleteRemoteBranch);
        // 收口留痕：明细（含并入基线的提交清单与变更统计，runner 采集）落目标会话行供事后查看。
        // 需求级收口的兄弟会话只置状态不落明细——查看时任意会话都能定位到代表行的明细。
        Instant finalizedAt = Instant.now();
        ent.setFinalizeDetail(result.detail());
        ent.setFinalizedAt(finalizedAt);
        ent.setUpdatedAt(finalizedAt);
        sessionRepo.save(ent);
        markRequirementWorkspaceFinalized(ent);
        return result;
    }

    /**
     * 收口记录查看（收口留痕）：无明细（未收口过/老 runner 未回传）返回 detail=null 的视图，
     * 由前端提示「无收口记录」，不抛 404（管理页批量探测友好）。
     */
    public com.devmind.session.dto.FinalizeDetailView finalizeDetail(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        String detail = ent.getFinalizeDetail();
        // 需求级收口：明细只落收口目标会话行；兄弟会话（无明细）回退查同需求最近一条有明细的
        if ((detail == null || detail.isBlank()) && ent.getRequirementId() != null
                && !ent.getRequirementId().isBlank()) {
            SessionEntity ref = sessionRepo
                    .findByRequirementIdOrderByCreatedAtDesc(ent.getRequirementId()).stream()
                    .filter(s -> s.getFinalizeDetail() != null && !s.getFinalizeDetail().isBlank())
                    .findFirst().orElse(null);
            if (ref != null) {
                return new com.devmind.session.dto.FinalizeDetailView(
                        ref.getWorkspaceState(), ref.getFinalizeDetail(), ref.getFinalizedAt());
            }
        }
        return new com.devmind.session.dto.FinalizeDetailView(
                ent.getWorkspaceState(), detail, ent.getFinalizedAt());
    }

    /**
     * CAP-51：需求粒度收口成功后的落库——目标会话行 + 同需求全部 OPEN 会话行置 FINALIZED，
     * 需求行 {@code workspace_state=FINALIZED}。
     *
     * <p>为什么连兄弟会话一起置位：会话行的 workspace_state 是存量兼容字段，但「重复收口 409」
     * 是靠「找不到 OPEN 会话」实现的——同需求的旧会话（如分析会话）留着 OPEN 会让第二次收口
     * 又挑中它、重复合并（FR-04 验收 3 要求重复收口 409）。</p>
     */
    private void markRequirementWorkspaceFinalized(SessionEntity ent) {
        Instant now = Instant.now();
        if (ent.getRequirementId() != null && !ent.getRequirementId().isBlank()) {
            requirementService.markWorkspaceFinalized(ent.getRequirementId());
            for (SessionEntity s : sessionRepo.findByRequirementIdOrderByCreatedAtDesc(ent.getRequirementId())) {
                if (SessionEntity.WORKSPACE_OPEN.equals(s.getWorkspaceState())) {
                    s.setWorkspaceState(SessionEntity.WORKSPACE_FINALIZED);
                    s.setUpdatedAt(now);
                    sessionRepo.save(s);
                }
            }
            return;
        }
        if (SessionEntity.WORKSPACE_OPEN.equals(ent.getWorkspaceState())) {
            ent.setWorkspaceState(SessionEntity.WORKSPACE_FINALIZED);
            ent.setUpdatedAt(now);
            sessionRepo.save(ent);
        }
    }

    /** CAP-42：当前操作者是否 admin（收口越权判定用；异常按非 admin 兜底） */
    private boolean isAdmin() {
        try {
            return identityService.currentUser()
                    .map(u -> com.devmind.auth.model.UserEntity.ROLE_ADMIN.equals(u.getRole()))
                    .orElse(false);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 订阅实时事件流，返回回放（环形缓冲快照）。服务端刚重启而 runner 尚未 hello 时，
     * 活动远程会话先回放 DB 历史并暂存订阅；对账存活后挂到重建的 runtime，清单外判 FAILED
     * 后直接通知订阅者。此处不能阻塞 WS 建连线程等最长 30 秒的 runner 重连。
     */
    public List<SessionEvent> subscribe(String id, Consumer<SessionEvent> consumer) {
        SessionHandle rt = runtimes.get(id);
        if (rt != null) {
            return rt.subscribe(consumer);
        }
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()
                || !SessionState.valueOf(ent.getStatus()).isActive()) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "会话不在运行中: " + id);
        }
        List<SessionEvent> history = events(id, -1, props.toRuntimeSettings().ringBuffer());
        Set<Consumer<SessionEvent>> pending = pendingRemoteSubs.computeIfAbsent(id,
                k -> ConcurrentHashMap.newKeySet());
        pending.add(consumer);
        // hello 可能发生在暂存前后：只接管当前 consumer，pending.add 本身可被 reattach 并发挂接，
        // 不能 drain 整组订阅后只给当前调用者 replay（会让同组其他订阅丢回放）。
        rt = runtimes.get(id);
        if (rt != null && pending.remove(consumer)) {
            if (pending.isEmpty()) {
                pendingRemoteSubs.remove(id, pending);
            }
            rt.subscribe(consumer);
            return rt.replay();
        }
        // 对账可能在订阅暂存前刚好判死：补读状态，避免留下永不再触发的孤儿订阅。
        SessionEntity latest = sessionRepo.findById(id).orElse(ent);
        if (rt == null && !SessionState.valueOf(latest.getStatus()).isActive()) {
            pending.remove(consumer);
            if (pending.isEmpty()) {
                pendingRemoteSubs.remove(id, pending);
            }
            throw new DevMindException(ErrorCode.NOT_FOUND, "会话不在运行中: " + id);
        }
        return history;
    }

    /** 暂存订阅转挂到 reattach 的 runtime（replay 已由 subscribe 从 DB 返回，不重复回放）。 */
    private void attachPendingRemoteSubs(String id, SessionHandle rt) {
        Set<Consumer<SessionEvent>> pending = pendingRemoteSubs.remove(id);
        if (pending != null) {
            pending.forEach(rt::subscribe);
        }
    }

    /** hello 清单外的会话通知等待窗口内的订阅；此时无 runtime 可用，状态由对账统一落库。 */
    private void notifyPendingRemoteExit(String id, String reason) {
        Set<Consumer<SessionEvent>> pending = pendingRemoteSubs.remove(id);
        if (pending == null || pending.isEmpty()) {
            return;
        }
        List<SessionEvent> history = events(id, -1, props.toRuntimeSettings().ringBuffer());
        long seq = history.isEmpty() ? 0 : history.get(history.size() - 1).seq();
        SessionEvent event = SessionEvent.of(seq + 1, "state", reason, "system",
                Instant.now().toEpochMilli(),
                Map.of("state", SessionState.FAILED.name(), "reason", reason));
        for (Consumer<SessionEvent> consumer : pending) {
            try {
                consumer.accept(event);
            } catch (Exception e) {
                log.debug("对账失败事件推送失败: session={} err={}", id, e.getMessage());
            }
        }
    }

    public void unsubscribe(String id, Consumer<SessionEvent> consumer) {
        Set<Consumer<SessionEvent>> pending = pendingRemoteSubs.get(id);
        if (pending != null) {
            pending.remove(consumer);
            if (pending.isEmpty()) {
                pendingRemoteSubs.remove(id, pending);
            }
        }
        SessionHandle rt = runtimes.get(id);
        if (rt != null) {
            rt.unsubscribe(consumer);
        }
    }

    // ---------------- CAP-54 工作区实时视图（旁路：最新值缓存 + WS 订阅，不入事件流/不落库） ----------------

    /** sessionId → 最新工作区快照（进程退出后保留最终态，删除会话时清除）。 */
    private final Map<String, Map<String, Object>> workspaceSnapshots = new ConcurrentHashMap<>();
    /** sessionId → 工作区快照订阅者（浏览器 WS /ws/sessions/{id} 的 workspace 帧）。 */
    private final Map<String, Set<Consumer<Map<String, Object>>>> workspaceSubs = new ConcurrentHashMap<>();

    /**
     * runner 上行 workspace_status（RemoteAgentBridge 路由至此）：认领本模块会话后缓存最新值
     * 并推订阅者。运行时在册按节点匹配；刚退出的尾帧运行时已注销，按 DB 归属节点兜底认领。
     */
    public void onWorkspaceStatus(String nodeId, String sessionId, Map<String, Object> snapshot) {
        SessionHandle h = runtimes.get(sessionId);
        if (!(h instanceof RemoteSessionRuntime r) || !r.nodeId().equals(nodeId)) {
            SessionEntity ent = sessionRepo.findById(sessionId).orElse(null);
            if (ent == null || !nodeId.equals(ent.getAgentNodeId())) {
                return; // 非本模块会话（chat 等）或节点不符——忽略
            }
        }
        workspaceSnapshots.put(sessionId, snapshot);
        Set<Consumer<Map<String, Object>>> subs = workspaceSubs.get(sessionId);
        if (subs != null) {
            for (Consumer<Map<String, Object>> c : subs) {
                try {
                    c.accept(snapshot);
                } catch (Exception e) {
                    log.debug("workspace 快照推送失败: session={} err={}", sessionId, e.getMessage());
                }
            }
        }
    }

    /** 最新缓存快照（WS 连接建立时补发；无 = runner 未推过/版本过低）。 */
    public Map<String, Object> latestWorkspaceSnapshot(String id) {
        SessionEntity ent = sessionRepo.findById(id).orElse(null);
        if (ent != null) {
            requireSessionRead(ent); // WS 线程无上下文时软边界放行
        }
        return workspaceSnapshots.get(id);
    }

    public void subscribeWorkspace(String id, Consumer<Map<String, Object>> consumer) {
        workspaceSubs.computeIfAbsent(id, k -> ConcurrentHashMap.newKeySet()).add(consumer);
    }

    public void unsubscribeWorkspace(String id, Consumer<Map<String, Object>> consumer) {
        Set<Consumer<Map<String, Object>>> subs = workspaceSubs.get(id);
        if (subs != null) {
            subs.remove(consumer);
            if (subs.isEmpty()) {
                workspaceSubs.remove(id, subs);
            }
        }
    }

    /**
     * 工作区只读查询透传（REST → workspace_query 帧 → runner 读盘/git）。
     * 协议版本门控在 connector 内（老 runner 409 引导升级）；查询失败抛 CONFLICT 带 runner 原因。
     */
    public Map<String, Object> workspaceQuery(String id, String action, String repo, String path) {
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无执行节点记录，工作区视图不可用");
        }
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "agent 模块未装配，无可用执行节点");
        }
        WorkspaceQueryResult r = connector.workspaceQuery(ent.getAgentNodeId(), id, action, repo, path);
        if (!r.ok()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    r.error() == null || r.error().isBlank() ? "工作区查询失败" : r.error());
        }
        return r.payload();
    }

    /**
     * CAP-58：终端单条命令透传（REST → terminal_exec 帧 → runner 在会话代码目录执行）。
     * 协议版本门控在 connector 内（老 runner 409 引导升级）；命令非零退出不抛，
     * 白名单拒绝/越界/会话不在本节点抛 CONFLICT 带 runner 原因。
     */
    public TerminalExecResult terminalExec(String id, String command, String cwd) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无执行节点记录，远程终端不可用");
        }
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "agent 模块未装配，无可用执行节点");
        }
        TerminalExecResult r = connector.terminalExec(ent.getAgentNodeId(), id, command, cwd);
        if (!r.ok()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    r.error() == null || r.error().isBlank() ? "终端命令执行失败" : r.error());
        }
        return r;
    }

    /**
     * CAP-59：Tab 补全透传（REST → terminal_complete 帧 → runner 在会话当前 cwd compgen）。
     * 协议版本门控在 connector 内（老 runner 409 引导升级）；补全失败抛 CONFLICT 带 runner 原因。
     */
    public com.devmind.common.agent.TerminalCompleteResult terminalComplete(String id, String input, String cwd) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无执行节点记录，远程终端不可用");
        }
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "agent 模块未装配，无可用执行节点");
        }
        com.devmind.common.agent.TerminalCompleteResult r =
                connector.terminalComplete(ent.getAgentNodeId(), id, input, cwd);
        if (!r.ok()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    r.error() == null || r.error().isBlank() ? "终端补全失败" : r.error());
        }
        return r;
    }

    /** CAP-59：取消执行中的终端命令（无进行中命令 runner 侧 no-op）。 */
    public void terminalCancel(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无执行节点记录，远程终端不可用");
        }
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            throw new DevMindException(ErrorCode.CONFLICT, "agent 模块未装配，无可用执行节点");
        }
        connector.terminalCancel(ent.getAgentNodeId(), id);
    }

    // ---------------- worktree / diff ----------------

    /**
     * CAP-31 diff（按库返回）：本地会话逐库 worktree diff（多库 = 聚合根下各子目录）；
     * 远程会话工作区在节点侧已随结束清理，走 {@link RemoteDiffService}（服务端克隆缓存 fetch + diff）。
     * 单库失败只填该行 error，不拖垮整组。
     */
    public List<RepoDiffView> diff(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        List<SessionRepoEntity> rows = sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(id);
        if (ent.getAgentNodeId() != null && !ent.getAgentNodeId().isBlank()) {
            return remoteDiffService.diff(ent, rows);
        }
        Project project = resolveProject(ent.getProjectId());
        if (project == null || ent.getWorktreePath() == null || ent.getWorktreePath().isBlank()) {
            return List.of();
        }
        Path root = Path.of(ent.getWorktreePath());
        if (rows.isEmpty()) {
            // 旧路径兼容：项目无仓库行，按 projects 镜像列单库
            WorktreeManager.DiffResult d = worktreeManager.diff(project, root);
            return List.of(RepoDiffView.of(project.name(), true, d.stat(), d.files()));
        }
        // 单库 cwd=worktree 本身；多库逐库定位聚合根下子目录（与 prepare 同算法推导）
        List<Path> dirs = rows.size() == 1 ? List.of(root)
                : WorkspaceService.childDirs(root, rows.stream().map(SessionRepoEntity::getName).toList());
        List<RepoDiffView> out = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            SessionRepoEntity row = rows.get(i);
            boolean primary = Boolean.TRUE.equals(row.getIsPrimary());
            try {
                WorktreeManager.DiffResult d = worktreeManager.diff(row.getBaseBranch(), dirs.get(i));
                out.add(RepoDiffView.of(row.getName(), primary, d.stat(), d.files()));
            } catch (Exception e) {
                out.add(RepoDiffView.error(row.getName(), primary, "diff 失败: " + e.getMessage()));
            }
        }
        return out;
    }

    public void removeWorktree(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        if (ent.getWorktreePath() == null || ent.getWorktreePath().isBlank()) {
            return;
        }
        if (resolveProject(ent.getProjectId()) == null) {
            return;
        }
        cleanupWorkspace(ent);
        ent.setWorktreePath(null);
        ent.setUpdatedAt(Instant.now());
        sessionRepo.save(ent);
    }

    /**
     * 手动清理节点固定工作区（页面「清理工作区」/ 工作区管理 tab，<b>禁 @Transactional</b>——
     * 内含 WS 阻塞等 ack）：校验（归属/状态/协议版本）→ 按 session_repos 快照重建 specs →
     * 下发 workspace_release 帧（丢弃语义：不合并不 push，runner 删 worktree + 本地分支）→
     * 成功落 RELEASED（需求级：同需求全部会话行 + 需求行回到「未开启」口径）。
     *
     * <p>与删除会话时的 {@link #releaseFixedWorkspace} 差别：那条只服务非需求会话且是删除前置；
     * 这条面向<b>需求级共享工作区</b>的手动清理（CAP-51 收口<b>保留</b>工作树、删除会话不回收
     * 需求工作树，此前无任何手动回收入口）。需求级释放会连带清理同需求其它会话共用的事实，
     * 有进行中会话占用时 409 挡住。</p>
     */
    public WorkspaceReleaseResult releaseWorkspace(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        String actor = identityService.currentActor();
        if (ent.getCreatedBy() != null && !ent.getCreatedBy().equals(actor) && !isAdmin()) {
            throw new DevMindException(ErrorCode.FORBIDDEN, "只有会话创建者或管理员可以清理工作区");
        }
        return releaseWorkspaceInternal(ent);
    }

    /**
     * CAP-114：去 actor 校验的内部释放入口（定时清理任务无登录态可调）——
     * 除归属校验外，状态/占用/协议门控与原 {@link #releaseWorkspace} 完全一致。
     */
    public WorkspaceReleaseResult releaseWorkspaceInternal(SessionEntity ent) {
        String id = ent.getId();
        if (ent.getWorkspaceState() == null || ent.getWorkspaceState().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "该会话无固定工作区（旧布局或非代码会话），无需清理");
        }
        if (SessionEntity.WORKSPACE_RELEASED.equals(ent.getWorkspaceState())) {
            throw new DevMindException(ErrorCode.CONFLICT, "工作区已清理，无需重复操作");
        }
        if (SessionState.valueOf(ent.getStatus()).isActive() || runtimes.containsKey(id)) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话仍在运行中，请先结束会话再清理工作区");
        }
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            throw new DevMindException(ErrorCode.CONFLICT, "历史本机会话（无执行节点）不可远程清理");
        }
        // 需求级共享防护：同需求其它会话进行中（被排除的自身已在上一步判过）→ 409
        if (isRequirementScoped(ent)) {
            precheckRequirementOccupancy(ent.getRequirementId(), id);
        }
        AgentNodeConnector connector = requireConnector();
        requireWorkspaceProtocol(connector, ent.getAgentNodeId(), ent.getWorkspaceKey());
        Project proj = resolveProject(ent.getProjectId());
        List<AgentLaunchCommand.RepoSpec> specs = buildRepoSpecs(proj,
                sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(id), ent.getBaseBranch(),
                worktreeManager.branchFor(ent.getRequirementId(), id), ent.getCreatedBy());
        if (specs.isEmpty()) {
            throw new DevMindException(ErrorCode.CONFLICT, "会话无仓库快照，无法清理（非代码会话）");
        }
        String wsOwner = requireWorkspaceOwner(ent.getWorkspaceOwner() != null
                && !ent.getWorkspaceOwner().isBlank() ? ent.getWorkspaceOwner() : ent.getCreatedBy());
        // 不动远端分支（删除远端走工作区管理 tab 的分支删除入口，语义分离）
        WorkspaceReleaseResult result = connector.releaseWorkspace(ent.getAgentNodeId(), id,
                ent.getProjectId(), wsOwner, specs, ent.getWorkspaceKey(), false);
        if (!result.ok()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "清理失败（工作区已保留，可处理后重试）: " + result.error());
        }
        markRequirementWorkspaceReleased(ent);
        return result;
    }

    /**
     * 需求级清理成功后的落库（镜像 {@link #markRequirementWorkspaceFinalized}）：
     * req- 键会话 → 同需求全部非 RELEASED 会话行置 RELEASED、需求行回「未开启」（工作区已不存在，
     * 再开会话会重建）；旧布局会话只置本行。
     */
    private void markRequirementWorkspaceReleased(SessionEntity ent) {
        Instant now = Instant.now();
        if (isRequirementScoped(ent) && ent.getRequirementId() != null
                && !ent.getRequirementId().isBlank()) {
            requirementService.markWorkspaceReleased(ent.getRequirementId());
            for (SessionEntity s : sessionRepo.findByRequirementIdOrderByCreatedAtDesc(ent.getRequirementId())) {
                if (s.getWorkspaceState() != null
                        && !SessionEntity.WORKSPACE_RELEASED.equals(s.getWorkspaceState())) {
                    s.setWorkspaceState(SessionEntity.WORKSPACE_RELEASED);
                    s.setUpdatedAt(now);
                    sessionRepo.save(s);
                }
            }
            return;
        }
        ent.setWorkspaceState(SessionEntity.WORKSPACE_RELEASED);
        ent.setUpdatedAt(now);
        sessionRepo.save(ent);
    }

    // ---------------- 删除会话 ----------------

    /**
     * 删除会话：杀进程（若在跑）→ 释放节点固定工作区（CAP-42）→ 清理本机 worktree（旧布局）
     * → 删除事件与记录。
     *
     * <p><b>禁 @Transactional</b>：方法内含阻塞 WS 往返（释放工作区等 runner ack，秒级），
     * 事务里等 ack 会长时间占库连接（同 {@link #finalizeWorkspace} 红线）；落库收敛到
     * {@link #purgeSession} 独立事务。</p>
     */
    public void deleteSession(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        SessionHandle rt = runtimes.remove(id);
        pendingRemoteSubs.remove(id);
        if (rt != null) {
            rt.unsubscribeAll();
            rt.kill();
        }
        workspaceSnapshots.remove(id); // CAP-54：旁路缓存随记录清除
        workspaceSubs.remove(id);
        releaseFixedWorkspace(ent);
        if (ent.getWorktreePath() != null && !ent.getWorktreePath().isBlank()) {
            try {
                cleanupWorkspace(ent);
            } catch (Exception e) {
                log.warn("删除会话时清理 worktree 失败: {} err={}", id, e.getMessage());
            }
        }
        purgeSession(id);
    }

    /**
     * CAP-42：删除会话前释放 runner 侧固定工作区（不合并、不 push——丢弃语义）。
     *
     * <p>为什么必须做：固定工作区按 (项目, 用户) 唯一占用，runner 的占用判定只看磁盘上
     * worktree 的检出分支。不释放就删记录 → 目录成孤儿：新会话 launch 必失败，而报错引导的
     * 「收口合并到基线」入口又随会话记录一起消失，该 (项目,用户) 永久锁死（2026-09-21
     * admq-manager/admin 实事故）。故失败<b>阻断删除</b>（fail-visible），不做静默跳过。</p>
     *
     * <p>无需释放的情形：workspace_state 为 null（旧布局/非代码会话）、已 FINALIZED
     * （目录随收口已删）、无执行节点（历史本机会话）、无仓库快照（非代码会话）。</p>
     *
     * <p><b>CAP-51 例外</b>：需求粒度会话（{@code workspace_key = req-<需求id>}）的工作区归<b>需求</b>所有
     * （同需求多会话共用一棵工作树），删除单个会话不得回收——否则删掉一个会话就把需求里别人的改动
     * 一起丢了。释放触发点改为需求删除（{@link #onRequirementDeleted}）与 runner 侧 GC。</p>
     */
    private void releaseFixedWorkspace(SessionEntity ent) {
        if (!SessionEntity.WORKSPACE_OPEN.equals(ent.getWorkspaceState())) {
            return;
        }
        if (isRequirementScoped(ent)) {
            log.info("需求粒度会话删除不释放共享工作树（归需求所有，见 CAP-51 FR-06）: session={} key={}",
                    ent.getId(), ent.getWorkspaceKey());
            return;
        }
        String nodeId = ent.getAgentNodeId();
        if (nodeId == null || nodeId.isBlank()) {
            return;
        }
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            return; // agent 模块未装配（裁剪部署/单测）：无节点可释放，沿用旧行为
        }
        List<AgentLaunchCommand.RepoSpec> specs = buildRepoSpecs(resolveProject(ent.getProjectId()),
                sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(ent.getId()), ent.getBaseBranch(),
                worktreeManager.branchFor(ent.getRequirementId(), ent.getId()), ent.getCreatedBy());
        if (specs.isEmpty()) {
            return;
        }
        String wsOwner = requireWorkspaceOwner(ent.getWorkspaceOwner() != null
                && !ent.getWorkspaceOwner().isBlank() ? ent.getWorkspaceOwner() : ent.getCreatedBy());
        WorkspaceReleaseResult result = connector.releaseWorkspace(nodeId, ent.getId(),
                ent.getProjectId(), wsOwner, specs, ent.getWorkspaceKey());
        if (!result.ok()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "释放节点固定工作区失败，会话未删除（可重试；或到节点手工删除该工作区后重试）: "
                            + result.error());
        }
        log.info("删除会话前已释放固定工作区: session={} detail={}", ent.getId(), result.detail());
    }

    /** CAP-51：会话是否绑定「需求级」工作区（req- 键；sid- 键仍按会话用完即弃）。 */
    private static boolean isRequirementScoped(SessionEntity ent) {
        String key = ent.getWorkspaceKey();
        return key != null && key.startsWith("req-");
    }

    // ---------------- CAP-51 FR-06：需求删除 → 释放需求工作树 ----------------

    /**
     * 释放专用单线程执行器：agent WS 每连接消息串行派发——需求删除事件是在
     * {@code RequirementService.delete} 的事务里同步发布的，而释放要阻塞等 runner ack（秒级），
     * 若同步跑在发起请求的线程/事件链上，ack 帧进不来必然 15s 超时（同
     * {@code RequirementFlowService.flowExecutor} 的同款事故，见 ws-event-chain-sync-launch-deadlock）。
     * 单线程保序且离开事件链。
     */
    private final java.util.concurrent.ExecutorService releaseExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "requirement-workspace-release");
                t.setDaemon(true);
                return t;
            });

    /**
     * CAP-51 FR-06：需求删除 → 释放该需求工作树（丢弃语义：不合并不 push）。异步执行，
     * <b>释放失败只告警不阻断删除</b>——需求已删，不能让用户卡在删除上；残留目录由 runner 侧
     * GC（无存活 pid + 超龄 + 无未提交改动 + 分支已推远端）兜底。
     */
    @org.springframework.context.event.EventListener
    public void onRequirementDeleted(RequirementDeletedEvent event) {
        releaseExecutor.submit(() -> releaseRequirementWorkspace(
                event.projectId(), event.requirementId(), event.workspaceOwner(), false));
    }

    /**
     * CAP-51 FR-06（2026-09-22 修订）：需求进终态（DONE/CANCELLED）→ 释放需求工作树
     * <b>并删除远端需求分支</b>（{@code deleteRemoteBranch: true}，协议 v13 可选字段——
     * 老 runner 只释放本地、远端分支留存，优雅降级）。与需求删除同一条链路：异步、
     * 失败只告警不阻断（状态已翻转，不能让用户卡住）。
     */
    @org.springframework.context.event.EventListener
    public void onRequirementTerminal(RequirementTerminalEvent event) {
        releaseExecutor.submit(() -> releaseRequirementWorkspace(
                event.projectId(), event.requirementId(), event.workspaceOwner(), true));
    }

    /** 需求删除触发的释放（3 参便捷重载，不动远端；单测同步驱动用）。 */
    void releaseRequirementWorkspace(String projectId, String requirementId, String workspaceOwner) {
        releaseRequirementWorkspace(projectId, requirementId, workspaceOwner, false);
    }

    /**
     * 需求工作树释放本体（包可见便于单测同步驱动；生产路径恒走 {@link #releaseExecutor}）：
     * 取该需求带 {@code req-<id>} 键的最近会话（键 + 仓库快照 + 归属用户/节点都从它读，
     * 需求行已删查不回来）→ 下发 {@code workspace_release}（带 key，runner 整块回收
     * {@code worktrees/<key>} 与本地需求分支；{@code deleteRemoteBranch=true} 时追加删远端
     * 需求分支——终态清理）。任何失败只记日志 + 通知，绝不向外抛。
     */
    void releaseRequirementWorkspace(String projectId, String requirementId, String workspaceOwner,
                                     boolean deleteRemoteBranch) {
        try {
            String key = worktreeManager.workspaceKeyFor(requirementId, null);
            SessionEntity ref = sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId).stream()
                    .filter(s -> key.equals(s.getWorkspaceKey()))
                    .filter(s -> s.getAgentNodeId() != null && !s.getAgentNodeId().isBlank())
                    .findFirst()
                    .orElse(null);
            if (ref == null) {
                return; // 该需求从未开过工作区（或只有存量旧布局会话）：无 key 可释放
            }
            AgentNodeConnector connector = connectorProvider.getIfAvailable();
            if (connector == null) {
                return; // agent 模块未装配（裁剪部署/单测）：无节点可释放
            }
            List<AgentLaunchCommand.RepoSpec> specs = buildRepoSpecs(resolveProject(projectId),
                    sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(ref.getId()),
                    ref.getBaseBranch(), worktreeManager.branchFor(requirementId, ref.getId()),
                    ref.getCreatedBy());
            if (specs.isEmpty()) {
                return;
            }
            String owner = workspaceOwner != null && !workspaceOwner.isBlank()
                    ? workspaceOwner
                    : (ref.getWorkspaceOwner() != null && !ref.getWorkspaceOwner().isBlank()
                    ? ref.getWorkspaceOwner() : ref.getCreatedBy());
            WorkspaceReleaseResult result = connector.releaseWorkspace(ref.getAgentNodeId(), ref.getId(),
                    projectId, requireWorkspaceOwner(owner), specs, ref.getWorkspaceKey(), deleteRemoteBranch);
            if (!result.ok()) {
                // 节点在线但释放失败（如目录被占用）：需求已删/已终态，只告警
                warnReleaseFailure(requirementId, result.error(), deleteRemoteBranch);
            } else {
                log.info("需求工作树已释放: req={} key={} deleteRemoteBranch={} detail={}",
                        requirementId, ref.getWorkspaceKey(), deleteRemoteBranch, result.detail());
            }
        } catch (Exception e) {
            // 节点离线（connector 抛 CONFLICT）/无仓库快照/归属名非法：一律只告警，目录由 GC 兜底
            warnReleaseFailure(requirementId, e.getMessage(), deleteRemoteBranch);
        }
    }

    /** 需求删除/终态后的释放失败告警（日志 + 通知；FR-06 要求失败可见但不阻断主流程）。 */
    private void warnReleaseFailure(String requirementId, String reason, boolean deleteRemoteBranch) {
        log.warn("需求工作树释放失败(不阻断主流程，目录由节点 GC 兜底): req={} deleteRemoteBranch={} err={}",
                requirementId, deleteRemoteBranch, reason);
        String scenario = deleteRemoteBranch
                ? "需求 " + requirementId + " 已进终态，但其节点工作树回收/远端需求分支清理失败（"
                : "需求 " + requirementId + " 已删除，但其节点工作树回收失败（";
        String tail = deleteRemoteBranch
                ? "）。目录会在节点上闲置，超期由 GC 回收；远端 feature 分支如需立即清理请到代码平台手工删除。"
                : "）。目录会在节点上闲置，超期由 GC 回收；如需立即清理请到节点手工删除。";
        try {
            notificationPublisher.publish(NotificationEvent.of("WORKSPACE_RELEASE_FAILED", null,
                    "需求工作区释放失败", scenario + reason + tail));
        } catch (Exception e) {
            log.debug("释放失败通知发布失败(忽略): {}", e.getMessage());
        }
    }

    /**
     * 删除落库（独立事务，由 {@link #deleteSession} 在 WS 往返之后调用）——批删需要事务，
     * 而 self-invocation 走不到代理上的 {@code @Transactional}，故显式 TransactionTemplate
     * （同 {@link #restoreOnStartup}）。
     */
    private void purgeSession(String id) {
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            eventRepo.deleteBySessionId(id);
            sessionRepoRepo.deleteBySessionId(id);
            sessionRepo.findById(id).ifPresent(sessionRepo::delete);
        });
    }

    /**
     * CAP-33 场景解析：scenarioCode 优先，templateCode 兼容等同（模板行已迁移为场景）。
     * 按 code 解析不查 enabled（旧模板语义）；PROJECT 场景限本项目会话使用。
     */
    private SessionScenarioEntity resolveScenario(CreateSessionRequest req, String projectId) {
        String code = req.scenarioCode() != null && !req.scenarioCode().isBlank()
                ? req.scenarioCode() : req.templateCode();
        if (code == null || code.isBlank()) {
            return null;
        }
        SessionScenarioEntity s = scenarioService.requireByCode(code);
        if (ScenarioService.SCOPE_PROJECT.equals(s.getScope())
                && (projectId == null || projectId.isBlank() || !projectId.equals(s.getProjectId()))) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "场景 " + code + " 是项目 " + s.getProjectId() + " 的私有场景，不能在当前项目下使用");
        }
        return s;
    }

    // ---------------- 启动/关闭 ----------------

    @PostConstruct
    public void restoreOnStartup() {
        // CAP-31 会话拆分：无项目的旧会话整体删除（含事件）——通用问答迁 /chats（CAP-30），
        // CAP-28 one-shot 历史同属此类（运行期即建即弃，删除无影响）
        List<SessionEntity> orphans = sessionRepo.findAll().stream()
                .filter(e -> e.getProjectId() == null || e.getProjectId().isBlank())
                .toList();
        if (!orphans.isEmpty()) {
            new TransactionTemplate(txManager).executeWithoutResult(tx -> {
                for (SessionEntity e : orphans) {
                    eventRepo.deleteBySessionId(e.getId());
                    sessionRepo.delete(e);
                }
            });
            log.info("存量无项目会话已清理: {} 条（通用问答请用 AI 问答 /chats）", orphans.size());
        }

        // 服务重启后，本机时代的进程已随旧实例消亡：遗留的"活动"状态标记 TERMINATED。
        // CAP-34 FR-04：远程会话（agent_node_id 非空）进程在 runner 侧可能仍存活，不在此判死——
        // 留给 runner 重连后的 hello 对账（onRemoteHello）：清单内 reattach，清单外 FAILED
        List<String> stale = List.of(SessionState.RUNNING.name(), SessionState.WAITING_INPUT.name(),
                SessionState.WAITING_AUTH.name());
        for (SessionEntity ent : sessionRepo.findAll()) {
            if (stale.contains(ent.getStatus())
                    && (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank())) {
                ent.setStatus(SessionState.TERMINATED.name());
                ent.setSummary("服务重启，会话已终止（进程随旧实例退出）");
                ent.setFinishedAt(Instant.now());
                ent.setUpdatedAt(Instant.now());
                sessionRepo.save(ent);
            }
        }
        log.info("启动恢复完成，遗留活动会话已标记 TERMINATED（远程会话留待 hello 对账）");
    }

    @PreDestroy
    public void shutdown() {
        releaseExecutor.shutdownNow();
        for (SessionHandle rt : runtimes.values()) {
            try {
                rt.kill();
            } catch (Exception e) {
                log.warn("关闭时终止会话异常: session={}", rt.id(), e);
            }
        }
        runtimes.clear();
    }

    // ---------------- 内部 ----------------

    private Project resolveProject(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            return null; // 无项目裸跑（fake 模式）
        }
        return projectService.requireProject(projectId);
    }

    /**
     * CAP-24 FR-03：解析会话提交身份 env（GIT_AUTHOR_NAME 等变量）。
     * 身份 = 用户在主库 remoteUrl host 的个人凭证署名 → 回退 displayName/username（仅 name）。
     * SPI 未装配/无项目/解析失败均返回空 Map（保持现状，系统 git 配置兜底）。
     */
    private Map<String, String> resolveGitEnv(String username, Project project) {
        GitAuthor author = resolveGitAuthor(username, project);
        if (author == null) {
            return Map.of();
        }
        Map<String, String> env = new java.util.HashMap<>();
        if (author.name() != null && !author.name().isBlank()) {
            env.put("GIT_AUTHOR_NAME", author.name());
            env.put("GIT_COMMITTER_NAME", author.name());
        }
        if (author.email() != null && !author.email().isBlank()) {
            env.put("GIT_AUTHOR_EMAIL", author.email());
            env.put("GIT_COMMITTER_EMAIL", author.email());
        }
        return Map.copyOf(env);
    }

    /**
     * CAP-24 身份解析本体（create 注入 env 与收口 merge 署名共用）：
     * 用户在主库 remoteUrl host 的个人凭证署名 → 回退 displayName/username（仅 name）。
     * SPI 未装配/无项目/解析失败均返回 null（调用方各自降级：create 不注入 env，
     * 收口帧不带身份字段 → runner 回退内置 devmind 署名）。
     * package-private 供 CAP-115 终端工作区收口复用同口径署名解析。
     */
    GitAuthor resolveGitAuthor(String username, Project project) {
        GitIdentityProvider provider = gitIdentityProvider != null ? gitIdentityProvider.getIfAvailable() : null;
        if (provider == null || username == null || username.isBlank()) {
            return null;
        }
        try {
            String repoHost = null;
            if (project != null) {
                String remoteUrl = projectService.primaryRepo(project.id()).getRemoteUrl();
                repoHost = hostOf(remoteUrl);
            }
            return provider.resolveAuthor(username, repoHost).orElse(null);
        } catch (Exception e) {
            // 身份解析失败不阻塞会话创建/收口
            log.debug("Git 提交身份解析失败(忽略): user={} err={}", username, e.getMessage());
            return null;
        }
    }

    /**
     * CAP-25：组装远程工作区描述（runner 据此 clone/fetch/切会话分支/结束 push）。
     * 降级一律返回 null（= 旧行为，节点 project.<id> 映射自理）：无项目 / 主库无 remoteUrl /
     * ssh 协议 / SPI 未装配 / 无可用凭据。token 仅随 launch 帧传输，严禁进日志。
     */
    private AgentLaunchCommand.RepoSpec buildRepoSpec(Project project, String baseBranch,
                                                      String branch, String actor) {
        if (project == null) {
            return null;
        }
        try {
            String remoteUrl = projectService.primaryRepo(project.id()).getRemoteUrl();
            if (remoteUrl == null || remoteUrl.isBlank()) {
                return null; // 纯本地库：远程会话无码可拉，走节点映射
            }
            String url = remoteUrl.trim();
            if (url.startsWith("git@") || url.startsWith("ssh://")) {
                log.warn("远程工作区降级：remote_url 为 ssh 协议（仅支持 http/https）: project={}", project.id());
                return null;
            }
            RepoGitGateway gw = repoGitGateway.getIfAvailable();
            if (gw == null) {
                log.warn("远程工作区降级：integration 未装配，无凭据可下发: project={}", project.id());
                return null;
            }
            // token 可空 = 匿名通道（公开仓库 / file://），与 CAP-23 匿名克隆口径一致；
            // 私有库匿名 clone 会在 runner 侧以清晰的 auth 错误失败（launch ack 回传）
            String token = gw.resolveToken(actor, hostOf(url), project.id()).orElse(null);
            if (token == null) {
                log.info("远程工作区走匿名通道（无个人 PAT / 绑定 Integration）: project={}", project.id());
            }
            return new AgentLaunchCommand.RepoSpec(url,
                    baseBranch != null && !baseBranch.isBlank() ? baseBranch : project.baseBranch(),
                    branch, token);
        } catch (Exception e) {
            log.warn("远程工作区描述组装失败(降级为节点自理): project={} err={}", project.id(), e.getMessage());
            return null;
        }
    }

    /**
     * CAP-31：解析本次会话的仓库快照（内存对象，随会话记录一并落库）。
     * repoIds 空 = 主库（旧行为）；非空校验均属该项目，缺一个都报错。排序：主库在前，其余按 sortOrder——
     * 快照 sortOrder 按此顺序重编（聚合根落主库 .devmind 下、launch repos 首元素=主库均依赖该顺序）。
     * baseBranch 覆盖只作用于主库，其余库用各自默认分支。
     */
    private List<SessionRepoEntity> resolveRepoSnapshot(Project project, CreateSessionRequest req,
                                                        String requirementId, String sessionId,
                                                        String baseBranch) {
        if (project == null) {
            return List.of();
        }
        List<RepoView> all = projectService.listRepos(project.id());
        if (all.isEmpty()) {
            return List.of();
        }
        List<RepoView> selected;
        if (req.repoIds() == null || req.repoIds().isEmpty()) {
            selected = all.stream().filter(RepoView::primary).limit(1).toList();
        } else {
            Set<Long> want = new HashSet<>(req.repoIds());
            selected = all.stream().filter(r -> want.contains(r.id())).toList();
            if (selected.size() != want.size()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "存在不属于项目 " + project.id() + " 的仓库: " + req.repoIds());
            }
        }
        if (selected.isEmpty()) {
            return List.of();
        }
        List<RepoView> ordered = new ArrayList<>(selected);
        ordered.sort(Comparator.comparing((RepoView r) -> !r.primary()).thenComparingInt(RepoView::sortOrder));
        String branch = worktreeManager.branchFor(requirementId, sessionId);
        Instant now = Instant.now();
        List<SessionRepoEntity> rows = new ArrayList<>();
        int order = 0;
        for (RepoView r : ordered) {
            SessionRepoEntity e = new SessionRepoEntity();
            e.setSessionId(sessionId);
            e.setProjectRepoId(r.id());
            e.setName(r.name());
            e.setRemoteUrl(r.remoteUrl());
            e.setLocalPath(r.path());
            e.setBaseBranch(r.primary()
                    ? baseBranch
                    : (r.defaultBranch() != null && !r.defaultBranch().isBlank()
                            ? r.defaultBranch() : project.baseBranch()));
            e.setBranch(branch);
            e.setIsPrimary(r.primary());
            e.setSortOrder(order++);
            e.setCreatedAt(now);
            rows.add(e);
        }
        return rows;
    }

    /** 快照行 → 工作区参数（保序：主库在前）。 */
    private static List<WorkspaceService.SessionRepoSpec> toWorkspaceSpecs(List<SessionRepoEntity> rows) {
        return rows.stream()
                .map(r -> new WorkspaceService.SessionRepoSpec(r.getName(), r.getLocalPath(), r.getBaseBranch()))
                .toList();
    }

    /**
     * CAP-31：按快照组装远程工作区描述列表（主库在前）。逐库解析 token（按各自 remoteUrl host）；
     * 无 remoteUrl / ssh 协议 / token 解析失败的库跳过（记日志），全跳过 = 空列表（降级为节点自理）。
     * token 仅随 launch 帧传输，严禁进日志。
     *
     * <p><b>CAP-51 FR-11 分支快照优先</b>：逐库分支取 {@code session_repos.branch} 落库快照，
     * 快照为空才用入参 {@code branch}（按需求维度推导的现算值）。命名规则变更后存量 CAP-42 会话的
     * 快照是 {@code feature/<sid>}，与现算值不符——收口/释放拿现算值去比对会被 runner 的
     * 「检出分支与会话分支不一致」挡下，故快照必优先。包可见便于单测。</p>
     */
    List<AgentLaunchCommand.RepoSpec> buildRepoSpecs(Project project, List<SessionRepoEntity> rows,
                                                     String baseBranch, String branch, String actor) {
        if (rows.isEmpty()) {
            // 旧路径兼容：无快照（项目无仓库行）按 projects 镜像列单库组装
            AgentLaunchCommand.RepoSpec single = buildRepoSpec(project, baseBranch, branch, actor);
            return single != null ? List.of(single) : List.of();
        }
        RepoGitGateway gw = repoGitGateway.getIfAvailable();
        if (gw == null) {
            log.warn("远程工作区降级：integration 未装配，无凭据可下发: project={}",
                    project != null ? project.id() : null);
            return List.of();
        }
        List<AgentLaunchCommand.RepoSpec> out = new ArrayList<>();
        for (SessionRepoEntity row : rows) {
            try {
                String url = row.getRemoteUrl() == null ? "" : row.getRemoteUrl().trim();
                if (url.isBlank()) {
                    log.warn("远程工作区跳过无 remoteUrl 的库（远程不拉取）: repo={}", row.getName());
                    continue;
                }
                if (url.startsWith("git@") || url.startsWith("ssh://")) {
                    log.warn("远程工作区跳过 ssh 协议的库（仅支持 http/https）: repo={}", row.getName());
                    continue;
                }
                // token 可空 = 匿名通道（公开仓库 / file://），与 CAP-23 匿名克隆口径一致
                String token = gw.resolveToken(actor, hostOf(url),
                        project != null ? project.id() : null).orElse(null);
                String rowBranch = row.getBranch() != null && !row.getBranch().isBlank()
                        ? row.getBranch() : branch;
                out.add(new AgentLaunchCommand.RepoSpec(url, row.getBaseBranch(), rowBranch,
                        token, row.getName()));
            } catch (Exception e) {
                log.warn("远程工作区描述组装失败(跳过该库): repo={} err={}", row.getName(), e.getMessage());
            }
        }
        return out;
    }

    /** CAP-31 工作区清理（快照驱动）：多库按快照重建聚合工作区倒序清理；单库/无快照走旧单库路径。 */
    private void cleanupWorkspace(SessionEntity ent) {
        Project project = resolveProject(ent.getProjectId());
        if (project == null) {
            return;
        }
        List<SessionRepoEntity> rows = sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(ent.getId());
        // CAP-51：分支按需求维度推导（与 prepare/launch 同口径）
        if (rows.size() > 1) {
            workspaceService.cleanupSessionWorkspace(toWorkspaceSpecs(rows), ent.getRequirementId(),
                    ent.getId(), Path.of(ent.getWorktreePath()));
        } else {
            workspaceService.cleanupSessionWorkspace(project, ent.getRequirementId(), ent.getId(),
                    Path.of(ent.getWorktreePath()));
        }
    }

    private static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            return java.net.URI.create(url.trim()).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void ensureCapacity() {
        long active = runtimes.values().stream().filter(r -> r.state().isActive()).count();
        if (active >= props.getMaxConcurrent()) {
            throw new DevMindException(ErrorCode.TOO_MANY_SESSIONS,
                    "并发会话数已达上限 " + props.getMaxConcurrent());
        }
    }

    /** CAP-21：取节点连接 SPI；devmind-agent 未装配时报错（远程会话不可用）。 */
    private AgentNodeConnector requireConnector() {
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        if (connector == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "远程 agent 模块未装配，无法创建远程会话");
        }
        return connector;
    }

    /** CAP-21 FR-03：平台默认执行节点（无默认或 agent 模块未装配 = null，调用方按 409 处理）。 */
    private String platformDefaultNodeId() {
        AgentNodeConnector connector = connectorProvider.getIfAvailable();
        return connector != null ? connector.defaultNodeId() : null;
    }

    /** FR-07：CSV → 去空白去空项的标签列表（null/空白 = 空列表 = 无标签门控）。 */
    private static List<String> parseCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(csv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /**
     * FR-02 + FR-07 节点路由（纯判定，可单测）：显式指定 > 场景预设（CAP-33）> 项目默认 >
     * 平台默认，requiredLabels 对每级门控；默认链皆不符且有标签要求时 pickNodeByLabels
     * 在线兜底；仍无命中 409。
     */
    static String routeAgentNode(String explicitNodeId, String scenarioPresetNodeId,
                                 String projectDefaultNodeId, String platformDefaultNodeId,
                                 List<String> requiredLabels, AgentNodeConnector connector,
                                 String requiredLabelsRaw) {
        if (explicitNodeId != null && !explicitNodeId.isBlank()) {
            if (!connector.nodeMatches(explicitNodeId, requiredLabels)) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "指定节点 " + explicitNodeId + " 不满足标签要求: " + requiredLabelsRaw);
            }
            return explicitNodeId;
        }
        for (String candidate : new String[]{scenarioPresetNodeId, projectDefaultNodeId, platformDefaultNodeId}) {
            if (candidate != null && !candidate.isBlank()
                    && connector.nodeMatches(candidate, requiredLabels)) {
                return candidate;
            }
        }
        if (!requiredLabels.isEmpty()) {
            String picked = connector.pickNodeByLabels(requiredLabels);
            if (picked != null && !picked.isBlank()) {
                return picked;
            }
        }
        throw new DevMindException(ErrorCode.CONFLICT, requiredLabels.isEmpty()
                ? "无可用执行节点：请显式指定执行节点，或配置项目默认/平台默认节点"
                : "无满足标签的在线节点: " + requiredLabelsRaw);
    }

    /**
     * CAP-115 反向占用预检：会话 create 的目标工作区键已被 OPEN 终端工作区登记 → 409 带占用方
     * （挂接 req- 键的终端工作区与该需求的编码会话互斥，双向防写冲突）。
     * package-private 供单测直接驱动。
     */
    void precheckTerminalWorkspaceOccupancy(String workspaceKey) {
        if (workspaceKey == null || workspaceKey.isBlank()) {
            return;
        }
        for (TerminalWorkspaceEntity tw : terminalWorkspaceRepo.findByWorkspaceKey(workspaceKey)) {
            if (TerminalWorkspaceService.STATE_OPEN.equals(tw.getState())) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "工作区 " + workspaceKey + " 已被终端工作区占用（创建人 "
                                + tw.getCreatedBy() + "），请先收口或释放该终端工作区再开新会话");
            }
        }
    }

    // ---------------- CAP-42/CAP-51：固定工作区（归属用户 / 需求级互斥 / 释放） ----------------

    /** runner 工作区目录名白名单（与 RunnerWorkspace.SAFE_ID 同口径） */
    private static final java.util.regex.Pattern WS_OWNER_ID =
            java.util.regex.Pattern.compile("[a-zA-Z0-9._-]+");
    /** 工作区保留目录名（GC/对账扫描桶 + 固定目录名），owner 禁用防撞名；CAP-51 起加 worktrees 桶 */
    private static final java.util.Set<String> WS_RESERVED_DIRS =
            java.util.Set.of("main", "sessions", "builds", "_chat", "work", "worktrees");

    /**
     * CAP-51 FR-09 协议门控（创建/resume/收口/释放共用）：<b>带 workspaceKey</b> 时要求 v10+
     * （老 runner 忽略该字段会落回 {@code work/} 旧布局，把不同需求写进同一目录，故属「必须认识」）；
     * <b>缺 key</b> 时退回 CAP-42 的 v7 门控（存量会话旧布局，字段缺席 = 旧语义，见 FR-11）。
     * CAP-115 M3：实现收敛到 {@link WorkspaceFinalizeCore}（终端工作区收口同口径）。
     */
    private static void requireWorkspaceProtocol(AgentNodeConnector connector, String nodeId,
                                                 String workspaceKey) {
        WorkspaceFinalizeCore.requireWorkspaceProtocol(connector, nodeId, workspaceKey);
    }

    /**
     * CAP-51 FR-03 需求级互斥预检（服务端视角友好报错；runner 侧 {@code ensureUserWorktree} 的
     * 检出分支比对仍是磁盘残留的最终防线）：同需求存在<b>进行中</b>会话（RUNNING/WAITING_INPUT/
     * WAITING_AUTH/SUSPENDED）→ 409「该需求已有进行中的会话 X」。
     *
     * <p>判定用会话<b>状态</b>而非 workspace_state=OPEN：OPEN 是「工作区未收口」而非「有进程在跑」，
     * 需求内多会话共用一棵工作树，拿 OPEN 当互斥会把「分析会话结束后直接起开发会话」也挡掉
     * （CAP-51 验收 1 明确要求可直接复用，且 FR-09 已声明新逻辑不读会话行的 workspace_state）。</p>
     *
     * <p>selfSessionId = 被 resume 的会话自身，必须排除（它正是该需求的占用方，不排除必自撞）；
     * 无需求会话（sid- 键）不预检——键天生独占，见 FR-07。</p>
     */
    void precheckRequirementOccupancy(String requirementId, String selfSessionId) {
        if (requirementId == null || requirementId.isBlank()) {
            return;
        }
        for (SessionEntity s : sessionRepo.findByRequirementIdOrderByCreatedAtDesc(requirementId)) {
            if (selfSessionId != null && selfSessionId.equals(s.getId())) {
                continue;
            }
            SessionState st;
            try {
                st = SessionState.valueOf(s.getStatus());
            } catch (Exception e) {
                continue; // 状态值异常的历史行不参与互斥
            }
            if (st.isActive() || st == SessionState.SUSPENDED) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "该需求已有进行中的会话 " + s.getId() + "，请先结束它或等待完成后再开新会话");
            }
        }
    }

    /**
     * CAP-42 FR-06：repo 会话固定工作区归属用户名。
     * 有登录态 = 当前操作者；无登录态（CAP-15/17 编排派发等异步链路，actor 回退 local）按
     * WI.ownerId → 需求.ownerId → WI.createdBy → 需求.createdBy → 项目.ownerId → 项目.createdBy
     * 回退链解析真实用户名（项目级兜底覆盖 Jira 同步需求这类 ownerId/createdBy 均落空的场景），
     * 解析不到 409 fail-visible（不落 local——多 WI 并发会全撞 &lt;proj&gt;/local/work）。
     */
    private String resolveWorkspaceOwner(WorkItemEntity workItem, RequirementEntity requirement) {
        String owner = resolveSessionActor(workItem, requirement);
        if (com.devmind.auth.IdentityService.LOCAL_USER.equals(owner)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "无法确定工作区归属用户（无登录态且工作单元/需求/项目均无归属人），"
                            + "请先为工作单元/需求指定负责人再派发会话");
        }
        return owner;
    }

    /**
     * 会话归属用户（createdBy / CAP-24 提交身份 / repo spec 归属共用）：有登录态 = 当前操作者；
     * 异步链路（actor 回退 local）按 WI.ownerId → 需求.ownerId → WI.createdBy → 需求.createdBy
     * → 项目归属（ownerId → createdBy）回退。与 {@link #resolveWorkspaceOwner} 同一条链，
     * 但<b>不抛错</b>——非 repo 会话没有工作区归属语义，解析不到就保持 local
     * （repo 会话会在 resolveWorkspaceOwner 处 409）。
     * package-private 供单测直接驱动。
     */
    String resolveSessionActor(WorkItemEntity workItem, RequirementEntity requirement) {
        String actor = identityService.currentActor();
        if (!com.devmind.auth.IdentityService.LOCAL_USER.equals(actor)) {
            return actor;
        }
        for (String candidate : new String[]{
                workItem != null ? workItem.getOwnerId() : null,
                requirement != null ? requirement.getOwnerId() : null,
                workItem != null ? workItem.getCreatedBy() : null,
                requirement != null ? requirement.getCreatedBy() : null,
                projectOwnerFallback(workItem, requirement)}) {
            if (candidate != null && !candidate.isBlank()
                    && !com.devmind.auth.IdentityService.LOCAL_USER.equals(candidate)) {
                return candidate;
            }
        }
        return actor;
    }

    /** 回退链末段：项目归属（ownerId → createdBy）；无项目 id / 项目缺失 / 查询异常均返回 null */
    private String projectOwnerFallback(WorkItemEntity workItem, RequirementEntity requirement) {
        String projectId = requirement != null ? requirement.getProjectId()
                : (workItem != null ? workItem.getProjectId() : null);
        if (projectId == null || projectId.isBlank()) {
            return null;
        }
        try {
            return projectService.fallbackOwner(projectId);
        } catch (Exception e) {
            log.debug("项目归属兜底查询失败(回退链继续落空): projectId={} err={}", projectId, e.getMessage());
            return null;
        }
    }

    /** CAP-42 FR-07：归属用户名白名单 + 保留名校验（存量非法用户名在此 fail-visible）；
     * package-private 供 CAP-115 终端工作区复用同口径校验 */
    static String requireWorkspaceOwner(String owner) {
        if (owner == null || !WS_OWNER_ID.matcher(owner).matches() || WS_RESERVED_DIRS.contains(owner)) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "用户名「" + owner + "」不能作为 runner 工作区目录名"
                            + "（需匹配 [a-zA-Z0-9._-] 且非保留名 main/sessions/builds/_chat/work），"
                            + "请联系管理员调整用户名");
        }
        return owner;
    }

    /**
     * CAP-33 FR-02：装配上下文包。场景绑定的资产失效（DevMindException 404）
     * 向上传播 fail-visible；其它装配异常降级为 null = 无上下文启动（沿用检索不阻塞语义）。
     *
     * @param lean CAP-52 FR-05 瘦上下文开关，取 {@link SessionContextService#isExecutionSession}
     * @param attachmentIds CAP-68 创建附带附件（create 取请求值，resume 取落库列；可空）
     */
    private SessionContextService.Prepared prepareContext(String sessionId, Project project,
                                                          SessionScenarioEntity scenario,
                                                          String renderedTaskSpec,
                                                          List<String> extraSkillIds,
                                                          List<Long> extraDocIds,
                                                          String requirementId,
                                                          boolean lean,
                                                          List<String> attachmentIds) {
        try {
            return sessionContextService.prepare(sessionId, project, scenario, renderedTaskSpec,
                    extraSkillIds, extraDocIds, requirementId, lean, attachmentIds);
        } catch (DevMindException de) {
            throw de;
        } catch (Exception e) {
            log.warn("上下文包装配失败(不带上下文启动): session={} err={}", sessionId, e.getMessage());
            return null;
        }
    }

    /** resume 场景解析（best-effort）：无场景/场景已删 → null（按原文恢复，不阻塞 resume）。 */
    private SessionScenarioEntity resumeScenario(SessionEntity ent) {
        if (ent.getScenarioCode() == null || ent.getScenarioCode().isBlank()) {
            return null;
        }
        try {
            return scenarioService.requireByCode(ent.getScenarioCode());
        } catch (DevMindException e) {
            log.warn("resume 时场景已删除，按原始任务恢复: session={} scenario={}",
                    ent.getId(), ent.getScenarioCode());
            return null;
        }
    }

    /**
     * CAP-33 FR-08：runtime 参数按场景「自动结束（秒）」预设覆盖全局 idleTimeout
     * （场景无预设 = 跟随全局；0 = 永不自动结束）。创建/resume/reattach 三处构造点共用。
     */
    private com.devmind.common.agent.runtime.RuntimeSettings runtimeSettingsFor(SessionScenarioEntity scenario) {
        com.devmind.common.agent.runtime.RuntimeSettings settings = props.toRuntimeSettings();
        if (scenario != null && scenario.getAutoFinishSec() != null) {
            settings = settings.withIdleTimeoutSec(scenario.getAutoFinishSec());
        }
        return settings;
    }

    /** {{requirement}} 占位符的需求标题（best-effort，需求已删除 = 置空）。 */
    private String requirementTitleOf(SessionEntity ent) {
        if (ent.getRequirementId() == null || ent.getRequirementId().isBlank()) {
            return null;
        }
        try {
            return requirementService.requireById(ent.getRequirementId()).getTitle();
        } catch (Exception e) {
            return null;
        }
    }

    /** CAP-33 FR-07：已注入上下文清单（装配时的快照 JSON；无快照 = 无上下文会话，404）。 */
    public String contextManifest(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionRead(ent);
        if (ent.getContextManifestJson() == null || ent.getContextManifestJson().isBlank()) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "会话无上下文快照: " + id);
        }
        return ent.getContextManifestJson();
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    // ---------------- CAP-21 远程事件入口（RemoteAgentBridge 路由至此） ----------------

    /** runner 回传的已解析事件 → 对应远程运行时 ingest（驱动状态机/落库/WS 广播）。 */
    public void onRemoteEvent(String nodeId, AgentEventFrame frame) {
        SessionHandle h = runtimes.get(frame.sessionId());
        if (h instanceof RemoteSessionRuntime r && r.nodeId().equals(nodeId)) {
            captureCliSessionId(frame);
            r.ingest(frame);
        }
    }

    /** init 事件 payload 带 claude 侧 session_id → 落库（resume 时以 --resume 续接对话历史）。 */
    private void captureCliSessionId(AgentEventFrame frame) {
        if (!"system".equals(frame.type()) || frame.payload() == null) {
            return;
        }
        Object subtype = frame.payload().get("subtype");
        Object cliId = frame.payload().get("sessionId");
        if (!"init".equals(subtype) || !(cliId instanceof String id) || id.isBlank()) {
            return;
        }
        sessionRepo.findById(frame.sessionId()).ifPresent(ent -> {
            if (!id.equals(ent.getCliSessionId())) {
                ent.setCliSessionId(id);
                sessionRepo.save(ent);
            }
        });
    }

    /** runner 侧子进程退出。 */
    public void onRemoteExit(String nodeId, String sessionId, int exitCode) {
        SessionHandle h = runtimes.get(sessionId);
        if (h instanceof RemoteSessionRuntime r && r.nodeId().equals(nodeId)) {
            r.handleExit(exitCode);
        }
    }

    /** runner hello 对账：不在存活清单里的会话标记 FAILED；清单内的恢复在线标记。 */
    public void onRemoteHello(String nodeId, List<String> activeSessionIds) {
        for (SessionHandle h : runtimes.values()) {
            if (h instanceof RemoteSessionRuntime r && r.nodeId().equals(nodeId)) {
                if (activeSessionIds != null && activeSessionIds.contains(r.id())) {
                    r.noteReconnected();
                } else {
                    r.markLost("runner 重连后对账：会话不在存活清单（进程已随 runner 旧实例退出）");
                }
            }
        }
        reconcileFromDb(nodeId, activeSessionIds);
    }

    /**
     * CAP-34 FR-04 服务端重启盲区：内存 runtimes 已丢失，DB 里该节点的活动状态存量会话
     * 按 hello 清单对账——清单内 reattach 重建 RemoteSessionRuntime 挂回（后续 event/exit 帧
     * 可路由）；清单外判 FAILED（进程已随 runner 旧实例退出）。
     */
    private void reconcileFromDb(String nodeId, List<String> activeSessionIds) {
        List<SessionEntity> stale = sessionRepo.findByAgentNodeIdAndStatusIn(nodeId,
                List.of(SessionState.RUNNING.name(), SessionState.WAITING_INPUT.name(),
                        SessionState.WAITING_AUTH.name()));
        for (SessionEntity ent : stale) {
            if (runtimes.containsKey(ent.getId())) {
                continue; // 内存对账已处理
            }
            if (activeSessionIds != null && activeSessionIds.contains(ent.getId())) {
                AgentNodeConnector connector = connectorProvider.getIfAvailable();
                if (connector == null) {
                    continue;
                }
                RemoteSessionRuntime rt = new RemoteSessionRuntime(ent.getId(), nodeId, connector,
                        eventSaver, listener, runtimeSettingsFor(resumeScenario(ent)));
                restoreRuntimeHistory(ent.getId(), rt);
                runtimes.put(ent.getId(), rt);
                attachPendingRemoteSubs(ent.getId(), rt);
                rt.noteReconnected();
                log.info("服务端重启后对账：会话 {} reattach 到节点 {}", ent.getId(), nodeId);
            } else {
                String reason = "服务端重启后对账：会话进程已不存在（不在 runner 存活清单）";
                ent.setStatus(SessionState.FAILED.name());
                ent.setSummary(reason);
                ent.setFinishedAt(Instant.now());
                ent.setUpdatedAt(Instant.now());
                sessionRepo.save(ent);
                notifyPendingRemoteExit(ent.getId(), reason);
                eventPublisher.publish(SimpleDomainEvent.of("session.completed", ent.getProjectId(),
                        ent.getWorkItemId(), ent.getCreatedBy(),
                        "会话 " + ent.getId() + " 失败（" + reason + "）",
                        "SESSION", ent.getId(), false));
                log.info("服务端重启后对账：会话 {} 判 FAILED（不在节点 {} 存活清单）", ent.getId(), nodeId);
            }
        }
    }

    /** 节点断线：该节点远程会话打失联标记事件，不判 FAILED。 */
    public void onNodeDisconnected(String nodeId) {
        for (SessionHandle h : runtimes.values()) {
            if (h instanceof RemoteSessionRuntime r && r.nodeId().equals(nodeId)) {
                r.noteDisconnected();
            }
        }
    }

    // ---------------- CAP-39 会话产出读取/按需回传 ----------------

    /** 列出已回传的产出文件（session_outputs 落库内容，按文件名排序）。
     *  CAP-83：附件产出带 attachmentId/contentType，sizeBytes 取附件元数据（附件已被用户
     *  从管理页删除时 meta 缺失 → sizeBytes=0，行仍展示，下载会 404）。 */
    public List<OutputFileView> listOutputs(String id) {
        requireSessionRead(requireEntity(id));
        var resolver = attachmentResolverProvider.getIfAvailable();
        return outputService.list(id).stream()
                .map(e -> {
                    if (e.isAttachment()) {
                        var meta = resolver == null ? java.util.Optional
                                .<com.devmind.common.attachment.AttachmentContentResolver.AttachmentMeta>empty()
                                : resolver.meta(e.getAttachmentId());
                        return new OutputFileView(e.getFileName(),
                                meta.map(m -> m.sizeBytes()).orElse(0L), e.getCreatedAt(),
                                e.getAttachmentId(), meta.map(m -> m.contentType()).orElse(null));
                    }
                    return new OutputFileView(e.getFileName(),
                            e.getContent() == null ? 0
                                    : e.getContent().getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                            e.getCreatedAt(), null, null);
                })
                .sorted(java.util.Comparator.comparing(OutputFileView::fileName))
                .toList();
    }

    /** 读产出内容；会话/产出不存在 404，附件产出（CAP-83）400 提示走 attachments raw 下载。 */
    public OutputContentView getOutputContent(String id, String fileName) {
        requireSessionRead(requireEntity(id));
        var entity = outputService.find(id, fileName)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                        "产出不存在: " + fileName + "（可尝试「从节点同步」后再查看）"));
        if (entity.isAttachment()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "二进制产出不支持文本预览: " + fileName + "（请下载查看）");
        }
        return new OutputContentView(fileName, entity.getContent());
    }

    /**
     * 触发 runner 即时回传产出（CAP-39 FR-01/02 collect_output 帧）。恒返回当前已存列表：
     * 历史本机会话/节点离线/老 runner/ runner 侧失败都降级为 message 提示（前端一次调用拿到
     * 最新列表与提示），仅会话不存在抛 404。
     */
    public CollectResultView collectOutputs(String id) {
        SessionEntity ent = requireEntity(id);
        requireSessionWrite(ent);
        boolean collected = false;
        String message = null;
        if (ent.getAgentNodeId() == null || ent.getAgentNodeId().isBlank()) {
            message = "历史本机会话无执行节点可同步，仅展示已回传产出";
        } else {
            AgentNodeConnector connector = connectorProvider.getIfAvailable();
            if (connector == null || !connector.isOnline(ent.getAgentNodeId())) {
                message = "执行节点不在线，仅展示已回传产出";
            } else {
                try {
                    AgentCollectResult ack = connector.collectOutput(ent.getAgentNodeId(), id);
                    collected = ack.ok();
                    if (!ack.ok()) {
                        message = "节点未回传新产出：" + (ack.error() == null ? "未知原因" : ack.error());
                    }
                } catch (DevMindException e) {
                    message = e.getMessage() + "；仅展示已回传产出";
                }
            }
        }
        return new CollectResultView(collected, message, listOutputs(id));
    }

    private SessionHandle requireRuntime(String id) {
        SessionHandle rt = runtimes.get(id);
        if (rt == null) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "会话不在运行中: " + id);
        }
        return rt;
    }

    private SessionEntity requireEntity(String id) {
        return sessionRepo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "会话不存在: " + id));
    }

    private SessionState liveState(SessionEntity ent) {
        SessionHandle rt = runtimes.get(ent.getId());
        return rt != null ? rt.state() : SessionState.valueOf(ent.getStatus());
    }

    private SessionView toView(SessionEntity ent, SessionState state) {
        List<String> repoNames = sessionRepoRepo.findBySessionIdOrderBySortOrderAscIdAsc(ent.getId())
                .stream().map(SessionRepoEntity::getName).toList();
        return toView(ent, state, repoNames);
    }

    private SessionView toView(SessionEntity ent, SessionState state, List<String> repoNames) {
        return new SessionView(
                ent.getId(), ent.getProjectId(), ent.getWorkItemId(), ent.getRequirementId(), ent.getTaskSpec(),
                state.name(), state, ent.getWorktreePath(), ent.getPid(),
                ent.getModel(), ent.getSummary(), ent.getAgentNodeId(), repoNames,
                ent.getCreatedBy(), ent.getWorkspaceState(),
                ent.getCreatedAt(), ent.getUpdatedAt(), ent.getFinishedAt(),
                ent.getCostUsd(), ent.getInputTokens(), ent.getOutputTokens(),
                ent.getCacheReadTokens(), ent.getCacheCreationTokens(), ent.getTurnCount(),
                attachmentRefsOf(ent));
    }

    /**
     * CAP-68：创建附带附件（sessions.attachment_ids CSV）→ 展示引用（开场气泡用）。
     * 只取元数据不读字节；附件已被生命周期硬删的条目跳过（raw 链接必 404，展示无意义），
     * 附件模块未装配时按裸 id 兜底（内容投送同样依赖该模块，此分支仅防御）。
     */
    private List<AttachmentRef> attachmentRefsOf(SessionEntity ent) {
        String csv = ent.getAttachmentIds();
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        AttachmentContentResolver resolver = attachmentResolverProvider.getIfAvailable();
        List<AttachmentRef> out = new ArrayList<>();
        for (String seg : csv.split("[,，]")) {
            String attachmentId = seg.trim();
            if (attachmentId.isEmpty()) {
                continue;
            }
            if (resolver == null) {
                out.add(new AttachmentRef(attachmentId, null, null));
                continue;
            }
            resolver.meta(attachmentId).ifPresent(m ->
                    out.add(new AttachmentRef(m.attachmentId(), m.originalName(), m.contentType())));
        }
        return out;
    }

    private void updateStatus(String id, SessionState st, String summary) {
        sessionRepo.findById(id).ifPresent(ent -> {
            ent.setStatus(st.name());
            if (summary != null) {
                ent.setSummary(summary);
            }
            if (st == SessionState.TERMINATED || st == SessionState.SUSPENDED) {
                ent.setFinishedAt(Instant.now());
            }
            ent.setUpdatedAt(Instant.now());
            sessionRepo.save(ent);
        });
    }

    private String shortId() {
        String base = "abcdefghijklmnopqrstuvwxyz0123456789";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            sb.append(base.charAt(ThreadLocalRandom.current().nextInt(base.length())));
        }
        return sb.toString();
    }

    private String preview(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replace('\n', ' ').replace('\r', ' ');
        return one.length() <= max ? one : one.substring(0, max) + "...";
    }
}
