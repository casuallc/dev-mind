package com.devmind.deploy.service;

import com.devmind.auth.IdentityService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import com.devmind.build.model.BuildEntity;
import com.devmind.build.service.BuildService;
import com.devmind.deploy.dto.CreateDeploymentRequest;
import com.devmind.deploy.dto.DeployStepRequest;
import com.devmind.deploy.dto.DeploymentView;
import com.devmind.deploy.dto.StepView;
import com.devmind.common.event.DomainEventPublisher;
import com.devmind.deploy.event.DeploymentCompletedEvent;
import com.devmind.deploy.model.DeploymentEntity;
import com.devmind.deploy.model.DeploymentStepEntity;
import com.devmind.deploy.model.DeployStep;
import com.devmind.deploy.repo.DeploymentRepository;
import com.devmind.deploy.repo.DeploymentStepRepository;
import com.devmind.execution.model.StepResult;
import com.devmind.execution.model.StepSpec;
import com.devmind.execution.runner.AgentNodeRouter;
import com.devmind.execution.runner.AgentNodeStepRunner;
import com.devmind.execution.template.ScriptTemplate;
import com.devmind.execution.template.ScriptTemplateService;
import com.devmind.execution.ws.ExecutionLogHub;
import com.devmind.notification.dto.ActionDef;
import com.devmind.notification.dto.NotificationDraft;
import com.devmind.notification.model.NotificationLevel;
import com.devmind.notification.service.NotificationService;
import com.devmind.project.EnvironmentService;
import com.devmind.project.ProjectService;
import com.devmind.project.WorkItemService;
import com.devmind.project.dto.WorkItemBrief;
import com.devmind.common.dto.PageView;
import com.devmind.project.model.EnvironmentEntity;

/**
 * CAP-09 部署编排：创建（渲染计划可见 + 幂等 FR-04）→ 异步执行（逐步走模板白名单 capability=deploy，
 * CAP-36 起渲染后经 exec 帧下发 runner 节点执行，备份步捕获 backup= 行 → backup_ref）
 * → 任一步失败自动回滚（FR-03）→ 状态机 PLANNED/RUNNING/SUCCESS/FAILED/ROLLED_BACK
 * → 通知（FR-06，成功 P1 / 失败·回滚 P0）。
 * 关键陷阱同构建：execute() 不标 @Transactional，save() 自身事务即时提交，否则异步 run() 看不到未提交行。
 */
@Service
public class DeploymentService {

    private static final Logger log = LoggerFactory.getLogger(DeploymentService.class);
    private static final Pattern BACKUP = Pattern.compile("(?im)^backup[:=]\\s*(.+)$");
    /** execStep 内置注入的参数名（与环境变量/步骤参数同级，不参与「无来源」判定） */
    private static final Set<String> BUILTIN_STEP_PARAMS =
            Set.of("env", "projectId", "agentNodeId", "serverId", "artifact", "backup");

    private final IdentityService identityService;
    private final ExecutorService deployExecutor = Executors.newVirtualThreadPerTaskExecutor();

    private final DeploymentRepository repo;
    private final DeploymentStepRepository stepRepo;
    private final DeployConfigService configService;
    private final ProjectService projectService;
    private final AgentNodeRouter agentNodeRouter;
    private final AgentNodeStepRunner agentNodeRunner;
    private final ScriptTemplateService templateService;
    private final BuildService buildService;
    private final NotificationService notificationService;
    private final ExecutionLogHub hub;
    private final ObjectMapper mapper;
    private final DomainEventPublisher eventPublisher;
    private final EnvironmentService environmentService;
    private final WorkItemService workItemService;
    /** 僵尸运行阈值（devmind.deploy.stale-timeout）：RUNNING 超此时长无终态 → 收割置 FAILED */
    private final Duration staleTimeout;
    /** CAP-108 M2 授权入口（可空：单测以 null 桩构造） */
    private final AuthorizationService authz;

    public DeploymentService(DeploymentRepository repo,
                             DeploymentStepRepository stepRepo,
                             DeployConfigService configService,
                             ProjectService projectService,
                             AgentNodeRouter agentNodeRouter,
                             AgentNodeStepRunner agentNodeRunner,
                             ScriptTemplateService templateService,
                             BuildService buildService,
                             NotificationService notificationService,
                             ExecutionLogHub hub,
                             ObjectMapper mapper,
                             DomainEventPublisher eventPublisher,
                             EnvironmentService environmentService,
                             WorkItemService workItemService,
                           IdentityService identityService,
                           @Value("${devmind.deploy.stale-timeout:PT2H}") Duration staleTimeout,
                           AuthorizationService authz) {
        this.identityService = identityService;
        this.repo = repo;
        this.stepRepo = stepRepo;
        this.configService = configService;
        this.projectService = projectService;
        this.agentNodeRouter = agentNodeRouter;
        this.agentNodeRunner = agentNodeRunner;
        this.templateService = templateService;
        this.buildService = buildService;
        this.notificationService = notificationService;
        this.hub = hub;
        this.mapper = mapper;
        this.eventPublisher = eventPublisher;
        this.environmentService = environmentService;
        this.workItemService = workItemService;
        this.staleTimeout = staleTimeout;
        this.authz = authz;
    }

    /** CAP-108 M2 软边界：有可信上下文（HTTP 入口）即 require；无上下文（内部异步）按系统语义放行 */
    private void requireIfContext(String operationId, ResourceTarget target) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require(operationId, target);
        }
    }

    /** 实例级目标：projectId 由服务端从实体反查，禁采用客户端传入值 */
    private static ResourceTarget deployTarget(DeploymentEntity d) {
        return ResourceTarget.inProject("DEPLOYMENT", String.valueOf(d.getId()), d.getProjectId());
    }

    @PreDestroy
    public void shutdown() {
        deployExecutor.shutdownNow();
    }

    // ---------------- 创建（FR-01/04） ----------------

    public DeploymentView create(CreateDeploymentRequest req) {
        requireIfContext("deploy.create", ResourceTarget.project(req.projectId()));
        projectService.requireProject(req.projectId());
        String projectId = req.projectId();
        boolean confirmRequired = req.confirmRequired() != null && req.confirmRequired();
        boolean force = req.force() != null && req.force();

        // 目标节点解析（CAP-36）：environmentId（环境：节点组+变量）优先补全 agentNodeId/env 名；
        // 显式 agentNodeId 直指节点；皆空走节点路由链（项目默认 > 平台默认），fail-fast 409
        String agentNodeId = req.agentNodeId();
        String envName = req.env();
        if (req.environmentId() != null) {
            EnvironmentEntity environment = environmentService.requireEnvironment(projectId, req.environmentId());
            envName = environment.getName();
            List<String> envNodes = environmentService.nodeIdsOf(environment);
            if (agentNodeId == null || agentNodeId.isBlank()) {
                if (envNodes.isEmpty()) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "环境 " + environment.getName() + " 未绑定节点，请传 agentNodeId 或在环境中配置");
                }
                agentNodeId = envNodes.get(0);
            } else if (!envNodes.isEmpty() && !envNodes.contains(agentNodeId.trim())) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "节点 " + agentNodeId + " 不属于环境 " + environment.getName() + " 的节点组");
            }
        }
        if (agentNodeId == null || agentNodeId.isBlank()) {
            agentNodeId = agentNodeRouter.route(null, projectService.requireProject(projectId).agentNodeId(), null);
        } else {
            agentNodeId = agentNodeId.trim();
        }
        agentNodeRouter.requireExecCapable(agentNodeId);

        String artifact = null;
        if (req.buildId() != null) {
            BuildEntity build = buildService.requireBuild(req.buildId());
            if (build.getArtifactRef() == null || build.getArtifactRef().isBlank()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "构建 " + req.buildId() + " 未登记产物（artifactRef 为空），无法部署");
            }
            artifact = build.getArtifactRef();
        }

        // FR-04 幂等：同 project+node+build 的 PLANNED/RUNNING/SUCCESS 视为重复部署
        if (!force && req.buildId() != null) {
            List<DeploymentEntity> dup = repo.findByProjectIdAndAgentNodeIdAndBuildIdAndStatusIn(
                    projectId, agentNodeId, req.buildId(),
                    List.of(DeploymentEntity.PLANNED, DeploymentEntity.RUNNING, DeploymentEntity.SUCCESS));
            if (!dup.isEmpty()) {
                DeploymentEntity first = dup.get(0);
                throw new DevMindException(ErrorCode.CONFLICT,
                        "该构建已存在部署记录 #" + first.getId() + "（" + first.getStatus() + "），如需重新部署请传 force=true");
            }
        }

        List<DeployStep> plan;
        if (req.plan() != null && !req.plan().isEmpty()) {
            plan = req.plan().stream()
                    .map(s -> new DeployStep(s.name(), s.type(), s.templateCode(),
                            s.params() == null ? Map.of() : new LinkedHashMap<>(s.params())))
                    .toList();
        } else {
            plan = parseSteps(configService.requireConfig(projectId).getStepsJson());
        }
        if (plan.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "部署计划为空");
        }
        // fail-fast：未选环境时没有环境变量基底，模板参数若无其他来源会在渲染期被静默替换为空串
        // （事故：dm_backup 的 DEPLOY_HOST/DEPLOY_PORT 渲染为空，ssh 把整段命令当端口报 Bad port，exit=255）
        if (req.environmentId() == null) {
            List<String> dangling = new ArrayList<>();
            for (DeployStep s : plan) {
                if (s.templateCode() == null || s.templateCode().isBlank()) {
                    continue;
                }
                ScriptTemplate tpl = templateService.requireTemplate(projectId, s.templateCode(), "deploy");
                for (ScriptTemplate.ParamSpec ps : tpl.params()) {
                    if (ps.name() == null || BUILTIN_STEP_PARAMS.contains(ps.name())) {
                        continue;
                    }
                    String stepVal = s.params() == null ? null : s.params().get(ps.name());
                    if (stepVal != null && !stepVal.isBlank()) {
                        continue;
                    }
                    if (ps.defaultValue() != null && !ps.defaultValue().isBlank()) {
                        continue;
                    }
                    dangling.add(tpl.code() + " 的 " + ps.name());
                }
            }
            if (!dangling.isEmpty()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "未选择环境（environmentId），以下模板参数无来源（环境变量/步骤参数/默认值），将渲染为空串: "
                                + String.join("、", dangling) + "。请选择环境或在步骤 params 中显式提供");
            }
        }

        DeploymentEntity d = new DeploymentEntity();
        d.setProjectId(projectId);
        d.setWorkItemId(req.workItemId());
        d.setAgentNodeId(agentNodeId);
        d.setEnvironmentId(req.environmentId());
        d.setBuildId(req.buildId());
        d.setEnv(envName == null || envName.isBlank() ? "test" : envName);
        d.setPlanJson(writeJson(plan));
        d.setStatus(DeploymentEntity.PLANNED);
        d.setCurrentStep(0);
        d.setConfirmRequired(confirmRequired);
        d.setConfirmed(!confirmRequired);
        d.setCreatedBy(identityService.currentActor());
        d.setCreatedAt(Instant.now());
        DeploymentEntity saved = repo.save(d);

        int seq = 1;
        for (DeployStep s : plan) {
            stepRepo.save(newStep(saved.getId(), seq++, s));
        }
        // CAP-17 FR-04：确认门部署创建即告警，通知中心可一键 confirm（确认+执行）
        if (confirmRequired) {
            try {
                notificationService.emit(new NotificationDraft(NotificationLevel.P0, "deploy.confirm.required",
                        "部署 #" + saved.getId() + " 待确认",
                        "环境 " + saved.getEnv() + " 的部署需人工确认后执行（构建 #" + saved.getBuildId() + "）",
                        "deployment", String.valueOf(saved.getId()), saved.getProjectId(),
                        List.of(new ActionDef("confirm", "确认并执行"))));
            } catch (Exception e) {
                log.warn("部署待确认通知发送失败: {}", e.getMessage());
            }
        }
        return toView(saved);
    }

    /** FR-07 确认门：confirmRequired 的部署需先确认才能执行 */
    public DeploymentView confirm(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.execute", deployTarget(d));
        if (!DeploymentEntity.PLANNED.equals(d.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "只有待执行（PLANNED）的部署可确认");
        }
        d.setConfirmed(true);
        repo.save(d);
        return toView(d);
    }

    /** 执行：不用 @Transactional（同构建），save 自身事务即时提交后异步 run() */
    public DeploymentView execute(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.execute", deployTarget(d));
        if (!DeploymentEntity.PLANNED.equals(d.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "只有待执行（PLANNED）的部署可执行");
        }
        if (d.isConfirmRequired() && !d.isConfirmed()) {
            throw new DevMindException(ErrorCode.CONFLICT, "该部署需先确认（POST /deployments/" + id + "/confirm）");
        }
        d.setStatus(DeploymentEntity.RUNNING);
        d.setStartedAt(Instant.now());
        repo.save(d);
        submitRun(d.getId());
        return toView(d);
    }

    /**
     * 提交异步执行。若调用方处于外层事务中（如通知动作 confirm+execute），
     * 必须等事务提交后再跑——否则 run() 读到提交前快照，后续 save 会用旧值覆盖已提交字段。
     */
    private void submitRun(Long deploymentId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    deployExecutor.submit(() -> run(deploymentId));
                }
            });
        } else {
            deployExecutor.submit(() -> run(deploymentId));
        }
    }

    /** 手动回滚（FR-03）：生成 rollback_of 指向原部署的新部署单（计划=配置的回滚步骤），并立即执行 */
    public DeploymentView rollback(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.rollback", deployTarget(d));
        if (DeploymentEntity.PLANNED.equals(d.getStatus()) || DeploymentEntity.RUNNING.equals(d.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "进行中的部署不可回滚");
        }
        if (DeploymentEntity.ROLLED_BACK.equals(d.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "该部署已回滚");
        }
        List<DeployStep> rb = rollbackStepsOf(d);
        if (rb.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目未配置回滚步骤，无法手动回滚");
        }
        DeploymentEntity nd = new DeploymentEntity();
        nd.setProjectId(d.getProjectId());
        nd.setWorkItemId(d.getWorkItemId());
        nd.setAgentNodeId(d.getAgentNodeId());
        nd.setBuildId(d.getBuildId());
        nd.setEnv(d.getEnv());
        nd.setPlanJson(writeJson(rb));
        nd.setStatus(DeploymentEntity.PLANNED);
        nd.setCurrentStep(0);
        nd.setRollbackOf(d.getId());
        nd.setConfirmRequired(false);
        nd.setConfirmed(true);
        nd.setCreatedBy("rollback");
        nd.setCreatedAt(Instant.now());
        DeploymentEntity saved = repo.save(nd);
        int seq = 1;
        for (DeployStep s : rb) {
            stepRepo.save(newStep(saved.getId(), seq++, s));
        }
        return execute(saved.getId()); // 自动执行回滚
    }

    // ---------------- 异步执行 ----------------

    private void run(Long deploymentId) {
        DeploymentEntity d = repo.findById(deploymentId).orElse(null);
        if (d == null) {
            return;
        }
        List<DeployStep> plan = parseSteps(d.getPlanJson());
        List<DeploymentStepEntity> steps = stepRepo.findByDeploymentIdOrderBySeqAsc(deploymentId);
        StringBuilder logs = new StringBuilder();
        Consumer<String> sink = line -> {
            synchronized (logs) {
                logs.append(line).append('\n');
            }
            hub.publishLog(topic(deploymentId), line);
        };
        String artifact = resolveArtifact(d);
        // 手动回滚部署单使用原始部署的备份引用
        String backupRef = d.getRollbackOf() != null ? originalBackupRef(d) : d.getBackupRef();

        boolean ok = true;
        String err = null;
        try {
            for (int i = 0; i < plan.size(); i++) {
                DeployStep s = plan.get(i);
                int seq = i + 1;
                DeploymentStepEntity se = stepBySeq(steps, seq);
                if (se == null) {
                    se = newStep(d.getId(), seq, s);
                    stepRepo.save(se);
                    steps.add(se);
                }
                se.setStatus(DeploymentStepEntity.RUNNING);
                se.setStartedAt(Instant.now());
                se.setDetail(null);
                d.setCurrentStep(seq);
                repo.save(d);
                stepRepo.save(se);
                hub.publishEvent(topic(deploymentId), "step", toStepView(se));
                sink.accept("===== 步骤 " + seq + "/" + plan.size() + " · " + label(s) + " =====");

                StepResult r = execStep(d, seq, s, backupRef, artifact, sink);
                if (r.ok()) {
                    se.setStatus(DeploymentStepEntity.SUCCESS);
                    se.setFinishedAt(Instant.now());
                    if ("backup".equalsIgnoreCase(s.type())) {
                        String ref = captureBackup(logs.toString());
                        if (ref != null) {
                            d.setBackupRef(ref);
                            backupRef = ref;
                            repo.save(d);
                            sink.accept("[备份登记] " + ref);
                        }
                    }
                } else {
                    ok = false;
                    err = failureReason(r);
                    se.setStatus(DeploymentStepEntity.FAILED);
                    se.setDetail(truncate(err, 500));
                    se.setFinishedAt(Instant.now());
                    sink.accept("[部署失败] " + err);
                }
                stepRepo.save(se);
                hub.publishEvent(topic(deploymentId), "step", toStepView(se));
                flushLogs(d, logs);
                if (!ok) {
                    break;
                }
            }

            if (ok) {
                // 手动回滚部署单：全部回滚步骤成功 → ROLLED_BACK（指向原始部署）
                d.setStatus(d.getRollbackOf() != null ? DeploymentEntity.ROLLED_BACK : DeploymentEntity.SUCCESS);
                repo.save(d);
                if (d.getRollbackOf() != null) {
                    notify(d, NotificationLevel.P1, "回滚成功 #" + d.getId(),
                            "原部署 #" + d.getRollbackOf() + " 已回滚到备份");
                } else {
                    notify(d, NotificationLevel.P1, "部署成功 #" + d.getId(),
                            "节点 " + d.getAgentNodeId() + " · 环境 " + d.getEnv()
                                    + (d.getBackupRef() == null ? "" : " · 备份 " + d.getBackupRef()));
                }
            } else if (d.getRollbackOf() == null) {
                // FR-03 自动回滚：无回滚步骤时直接 FAILED
                List<DeployStep> rbSteps = rollbackStepsOf(d);
                if (rbSteps.isEmpty()) {
                    d.setStatus(DeploymentEntity.FAILED);
                    d.setErrorSummary(truncate(err, 2000) + "（未配置回滚步骤）");
                    repo.save(d);
                    notify(d, NotificationLevel.P0, "部署失败 #" + d.getId(), "原因: " + err + "（未配置回滚步骤）");
                } else {
                    sink.accept("[回滚] 部署失败，开始自动回滚…");
                    boolean rbOk = runRollback(d, rbSteps, backupRef, logs, sink);
                    if (rbOk) {
                        d.setStatus(DeploymentEntity.ROLLED_BACK);
                        d.setErrorSummary(truncate(err, 2000));
                        repo.save(d);
                        notify(d, NotificationLevel.P0, "部署失败已自动回滚 #" + d.getId(), "原因: " + err + "（已恢复备份）");
                    } else {
                        d.setStatus(DeploymentEntity.FAILED);
                        d.setErrorSummary("部署失败且回滚失败: " + err);
                        repo.save(d);
                        notify(d, NotificationLevel.P0, "部署失败且回滚失败 #" + d.getId(), "原因: " + err);
                    }
                }
            } else {
                d.setStatus(DeploymentEntity.FAILED);
                d.setErrorSummary("回滚失败: " + err);
                repo.save(d);
                notify(d, NotificationLevel.P0, "回滚失败 #" + d.getId(), "原因: " + err);
            }
        } catch (Exception e) {
            log.warn("部署 {} 异常: {}", deploymentId, e.toString());
            d.setStatus(DeploymentEntity.FAILED);
            d.setErrorSummary("部署异常: " + rootMessage(e));
            repo.save(d);
            notify(d, NotificationLevel.P0, "部署异常 #" + d.getId(), rootMessage(e));
        } finally {
            d.setLogsText(logs.toString());
            d.setFinishedAt(Instant.now());
            repo.save(d);
            hub.done(topic(deploymentId), d.getStatus());
            try {
                // CAP-10 FR-05：发布终态事件，供自动回归监听（异常不影响主流程）
                eventPublisher.publish(new DeploymentCompletedEvent(
                        d.getId(), d.getProjectId(), d.getAgentNodeId(), DeploymentEntity.SUCCESS.equals(d.getStatus())));
            } catch (Exception ex) {
                log.warn("发布部署完成事件失败: {}", ex.getMessage());
            }
        }
    }

    /** 执行回滚步骤（追加为当前部署单的新步骤，逐项可见）；全部成功才返回 true */
    private boolean runRollback(DeploymentEntity d, List<DeployStep> rb, String backupRef,
                                StringBuilder logs, Consumer<String> sink) {
        List<DeploymentStepEntity> existing = stepRepo.findByDeploymentIdOrderBySeqAsc(d.getId());
        int base = existing.isEmpty() ? 0 : existing.get(existing.size() - 1).getSeq();
        String artifact = resolveArtifact(d);
        boolean allOk = true;
        for (int i = 0; i < rb.size(); i++) {
            DeployStep s = rb.get(i);
            int seq = base + i + 1;
            DeploymentStepEntity se = newStep(d.getId(), seq, s);
            se.setStatus(DeploymentStepEntity.RUNNING);
            se.setStartedAt(Instant.now());
            stepRepo.save(se);
            hub.publishEvent(topic(d.getId()), "step", toStepView(se));
            sink.accept("===== 回滚步骤 " + (i + 1) + "/" + rb.size() + " · " + label(s) + " =====");
            StepResult r = execStep(d, seq, s, backupRef, artifact, sink);
            if (r.ok()) {
                se.setStatus(DeploymentStepEntity.SUCCESS);
                se.setFinishedAt(Instant.now());
            } else {
                allOk = false;
                String e = failureReason(r);
                se.setStatus(DeploymentStepEntity.FAILED);
                se.setDetail(truncate(e, 500));
                se.setFinishedAt(Instant.now());
                sink.accept("[回滚失败] " + e);
            }
            stepRepo.save(se);
            hub.publishEvent(topic(d.getId()), "step", toStepView(se));
            if (!allOk) {
                break;
            }
        }
        return allOk;
    }

    /** 渲染模板（白名单 capability=deploy，环境变量作基底参数）→ exec 帧下发节点执行（CAP-36） */
    private StepResult execStep(DeploymentEntity d, int stepIndex, DeployStep s, String backupRef, String artifact,
                                Consumer<String> sink) {
        Map<String, String> p = new LinkedHashMap<>();
        // 环境变量作为基底参数注入（步骤 params 与内置变量可覆盖同名项）
        if (d.getEnvironmentId() != null) {
            try {
                p.putAll(environmentService.variablesOf(
                        environmentService.requireEnvironment(d.getProjectId(), d.getEnvironmentId())));
            } catch (DevMindException e) {
                // 环境创建后被删除：跳过注入，不阻断执行
                log.debug("部署 {} 的环境 {} 已不可用，跳过变量注入", d.getId(), d.getEnvironmentId());
            }
        }
        if (s.params() != null) {
            p.putAll(s.params());
        }
        p.put("env", d.getEnv() == null ? "" : d.getEnv());
        p.put("projectId", d.getProjectId());
        p.put("agentNodeId", d.getAgentNodeId());
        // serverId 形参保留（历史模板可能引用 ${serverId}），值为节点 id
        p.put("serverId", d.getAgentNodeId());
        p.put("artifact", artifact == null ? "" : artifact);
        p.put("backup", backupRef == null ? "" : backupRef);
        try {
            String command = templateService.renderTemplate(d.getProjectId(), s.templateCode(), "deploy", p);
            return agentNodeRunner.runStep(d.getAgentNodeId(), d.getProjectId(), "deploy-" + d.getId(), stepIndex,
                    new StepSpec(label(s), command, null, "deploy"), Map.of(), null, sink);
        } catch (Exception e) {
            return StepResult.failed(-1, rootMessage(e));
        }
    }

    // ---------------- 查询 ----------------

    /**
     * 僵尸运行收割：RUNNING 超过阈值（默认 2h）无终态 → 置 FAILED + P0 通知。
     * PLANNED（待确认/待执行）是合法停留态，不收割。不发 DeploymentCompletedEvent——
     * 收割是异常终态，不应触发 CAP-10 自动回归链路。
     */
    @Scheduled(fixedDelayString = "${devmind.deploy.stale-reaper-delay-ms:60000}",
            initialDelayString = "${devmind.deploy.stale-reaper-initial-delay-ms:90000}")
    public void reapStale() {
        Instant before = Instant.now().minus(staleTimeout);
        List<DeploymentEntity> stale = repo.findByStatusInAndCreatedAtBefore(
                List.of(DeploymentEntity.RUNNING), before);
        for (DeploymentEntity d : stale) {
            d.setStatus(DeploymentEntity.FAILED);
            d.setErrorSummary("运行超时（" + staleTimeout.toMinutes() + " 分钟未出终态），系统判定僵尸并收割");
            d.setFinishedAt(Instant.now());
            repo.save(d);
            hub.done(topic(d.getId()), DeploymentEntity.FAILED);
            log.warn("僵尸部署已收割: #{} projectId={} createdAt={}", d.getId(), d.getProjectId(), d.getCreatedAt());
            notify(d, NotificationLevel.P0, "部署超时收割 #" + d.getId(),
                    "RUNNING 超过 " + staleTimeout.toMinutes() + " 分钟未出终态，已置 FAILED；"
                            + "请检查执行节点与部署日志后视情况重试或回滚");
        }
    }

    public DeploymentEntity require(Long id) {
        return repo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "部署记录不存在: " + id));
    }

    public DeploymentView get(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.read", deployTarget(d));
        return toView(d, brief(d.getWorkItemId()));
    }

    /**
     * 部署历史分页：status 空=不限，按 createdAt 倒序。
     * page 从 0 起，size 限制 [1, 200]（与需求列表同一约定，防全量拉取）。
     */
    public PageView<DeploymentView> history(String projectId, String status, int page, int size) {
        requireIfContext("deploy.read", ResourceTarget.project(projectId));
        int p = Math.max(0, page);
        int s = Math.min(Math.max(1, size), 200);
        PageRequest pageable = PageRequest.of(p, s, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<DeploymentEntity> result = status == null || status.isBlank()
                ? repo.findByProjectId(projectId, pageable)
                : repo.findByProjectIdAndStatus(projectId, status.trim().toUpperCase(), pageable);
        Map<String, WorkItemBrief> briefs = briefsOf(
                result.getContent().stream().map(DeploymentEntity::getWorkItemId).toList());
        return new PageView<>(result.getContent().stream()
                .map(d -> toView(d, briefs.get(d.getWorkItemId()))).toList(),
                result.getTotalElements(), p, s);
    }

    public String logs(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.read", deployTarget(d));
        return d.getLogsText();
    }

    public void delete(Long id) {
        DeploymentEntity d = require(id);
        requireIfContext("deploy.delete", deployTarget(d));
        if (DeploymentEntity.RUNNING.equals(d.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "部署运行中不可删除");
        }
        stepRepo.deleteAll(stepRepo.findByDeploymentIdOrderBySeqAsc(id));
        repo.delete(d);
    }

    // ---------------- 视图 ----------------

    public DeploymentView toView(DeploymentEntity d) {
        return toView(d, null);
    }

    public DeploymentView toView(DeploymentEntity d, WorkItemBrief workItem) {
        List<DeployStepRequest> planView = parseSteps(d.getPlanJson()).stream()
                .map(s -> new DeployStepRequest(s.name(), s.type(), s.templateCode(), s.params()))
                .toList();
        List<StepView> steps = stepRepo.findByDeploymentIdOrderBySeqAsc(d.getId()).stream()
                .map(this::toStepView).toList();
        return new DeploymentView(d.getId(), d.getProjectId(), d.getWorkItemId(), d.getAgentNodeId(),
                d.getEnvironmentId(), d.getBuildId(),
                d.getEnv(), d.getStatus(), d.getCurrentStep(), d.getBackupRef(), d.getRollbackOf(),
                d.isConfirmRequired(), d.isConfirmed(), d.getErrorSummary(), d.getCreatedBy(),
                d.getStartedAt(), d.getFinishedAt(), d.getCreatedAt(), planView, steps, workItem);
    }

    /** 单条摘要（详情出参用）；workItemId 为空或已删除返回 null。 */
    private WorkItemBrief brief(String workItemId) {
        return workItemId == null ? null : briefsOf(List.of(workItemId)).get(workItemId);
    }

    /** 批量摘要（列表出参用）：一次批量查，避免逐行 N+1。 */
    private Map<String, WorkItemBrief> briefsOf(List<String> workItemIds) {
        List<String> ids = workItemIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        // 空表禁 Map.of()：历史记录可未关联工作单元，调用方 get(null) 时 MapN 抛 NPE
        return ids.isEmpty() ? new java.util.HashMap<>() : workItemService.briefsByIds(ids);
    }

    // ---------------- 内部 ----------------

    private String resolveArtifact(DeploymentEntity d) {
        if (d.getBuildId() != null) {
            try {
                BuildEntity b = buildService.requireBuild(d.getBuildId());
                return b.getArtifactRef() == null ? "" : b.getArtifactRef();
            } catch (Exception e) {
                return "";
            }
        }
        return "";
    }

    private String originalBackupRef(DeploymentEntity d) {
        if (d.getRollbackOf() == null) {
            return null;
        }
        return repo.findById(d.getRollbackOf()).map(DeploymentEntity::getBackupRef).orElse(null);
    }

    /** 项目配置的回滚步骤；未配置时返回空列表（自动回滚降级为直接 FAILED） */
    private List<DeployStep> rollbackStepsOf(DeploymentEntity d) {
        try {
            return parseSteps(configService.requireConfig(d.getProjectId()).getRollbackStepsJson());
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 失败原因：节点执行器已给出错误摘要（含 stderr 回流），退化为 exit 码 */
    private String failureReason(StepResult r) {
        return r.error() == null || r.error().isBlank() ? "exit=" + r.exitCode() : r.error();
    }

    /** 备份步在日志中输出 backup= 或 backup: 行即登记备份引用（最后一个生效） */
    private String captureBackup(String logs) {
        if (logs == null) {
            return null;
        }
        Matcher m = BACKUP.matcher(logs);
        String last = null;
        while (m.find()) {
            last = m.group(1).trim();
        }
        return last == null || last.isBlank() ? null : last;
    }

    private void flushLogs(DeploymentEntity d, StringBuilder logs) {
        synchronized (logs) {
            d.setLogsText(logs.toString());
        }
        repo.save(d);
    }

    private void notify(DeploymentEntity d, NotificationLevel level, String title, String body) {
        try {
            notificationService.emit(new NotificationDraft(level, "deploy", title, body,
                    "deployment", String.valueOf(d.getId()), d.getProjectId(), List.of()));
        } catch (Exception e) {
            log.warn("部署通知发送失败: {}", e.getMessage());
        }
    }

    private DeploymentStepEntity stepBySeq(List<DeploymentStepEntity> steps, int seq) {
        for (DeploymentStepEntity s : steps) {
            if (s.getSeq() != null && s.getSeq() == seq) {
                return s;
            }
        }
        return null;
    }

    private DeploymentStepEntity newStep(Long deploymentId, int seq, DeployStep s) {
        DeploymentStepEntity se = new DeploymentStepEntity();
        se.setDeploymentId(deploymentId);
        se.setSeq(seq);
        se.setName(s.name());
        se.setType(s.type());
        se.setStatus(DeploymentStepEntity.PENDING);
        return se;
    }

    /** 执行底座 WS topic：部署用 deploymentId 字符串（与 /ws/deployments/{id}/stream 对应） */
    private String topic(Long deploymentId) {
        return String.valueOf(deploymentId);
    }

    private StepView toStepView(DeploymentStepEntity e) {
        return new StepView(e.getId(), e.getSeq(), e.getName(), e.getType(), e.getStatus(),
                e.getDetail(), e.getStartedAt(), e.getFinishedAt());
    }

    private String label(DeployStep s) {
        return s.name() == null || s.name().isBlank() ? s.type() : s.name();
    }

    private List<DeployStep> parseSteps(String json) {
        return configService.parse(json);
    }

    private String writeJson(List<DeployStep> steps) {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (DeployStep s : steps) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", s.name());
                m.put("type", s.type());
                m.put("templateCode", s.templateCode());
                m.put("params", s.params() == null ? Map.of() : s.params());
                out.add(m);
            }
            return mapper.writeValueAsString(out);
        } catch (Exception e) {
            throw new DevMindException(ErrorCode.INTERNAL, "部署计划序列化失败");
        }
    }

    private String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max) + "…[截断]";
    }

    private String rootMessage(Throwable t) {
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }
}
