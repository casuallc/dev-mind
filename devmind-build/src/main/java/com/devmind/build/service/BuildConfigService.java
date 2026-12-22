package com.devmind.build.service;

import com.devmind.build.config.BuildProperties;
import com.devmind.build.dto.BuildConfigRequest;
import com.devmind.build.dto.BuildConfigView;
import com.devmind.build.model.BuildConfigEntity;
import com.devmind.build.repo.BuildConfigRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.common.authz.AuthorizationService;
import com.devmind.common.authz.ExecutionContextHolder;
import com.devmind.common.authz.ResourceTarget;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * CAP-08 FR-02 构建配置：每项目一份（executor/执行节点/并发上限），无记录时给默认值。
 * CAP-36：executor ∈ LOCAL | AGENT（runner 节点执行），REMOTE/SSH 已下线。
 * CAP-108 M2：get 挂 build.read（软边界，内部编排调用同样过），update 挂 build.manage。
 */
@Service
public class BuildConfigService {

    private final BuildConfigRepository repo;
    private final BuildProperties props;
    /** CAP-108 M2 授权入口（可空：单测以 null 桩构造） */
    private final AuthorizationService authz;

    public BuildConfigService(BuildConfigRepository repo, BuildProperties props,
                              AuthorizationService authz) {
        this.repo = repo;
        this.props = props;
        this.authz = authz;
    }

    private void requireIfContext(String operationId, String projectId) {
        if (authz != null && ExecutionContextHolder.current().isPresent()) {
            authz.require(operationId, ResourceTarget.project(projectId));
        }
    }

    /** 读取配置，缺失时返回默认视图（不落库，展示即可） */
    public BuildConfigView get(String projectId) {
        requireIfContext("build.read", projectId);
        return toView(repo.findByProjectId(projectId).orElseGet(() -> {
            BuildConfigEntity d = new BuildConfigEntity();
            d.setProjectId(projectId);
            d.setExecutor("LOCAL");
            d.setConcurrencyLimit(props.getDefaultConcurrency());
            return d;
        }));
    }

    @Transactional
    public BuildConfigView update(String projectId, BuildConfigRequest req) {
        requireIfContext("build.manage", projectId);
        String executor = req.executor() == null || req.executor().isBlank() ? "LOCAL" : req.executor().trim().toUpperCase();
        if (!"LOCAL".equals(executor) && !"AGENT".equals(executor)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "executor 只能是 LOCAL 或 AGENT");
        }
        int limit = req.concurrencyLimit() != null && req.concurrencyLimit() > 0 ? req.concurrencyLimit() : props.getDefaultConcurrency();
        BuildConfigEntity e = repo.findByProjectId(projectId).orElseGet(() -> {
            BuildConfigEntity n = new BuildConfigEntity();
            n.setProjectId(projectId);
            return n;
        });
        e.setExecutor(executor);
        e.setAgentNodeId(req.agentNodeId() == null || req.agentNodeId().isBlank() ? null : req.agentNodeId().strip());
        e.setConcurrencyLimit(limit);
        // CAP-73：outputDir 可空（空 = 不可用于验证），相对工作区根，禁止绝对路径与 ..
        String outputDir = req.outputDir() == null || req.outputDir().isBlank() ? null : req.outputDir().strip();
        if (outputDir != null && (outputDir.startsWith("/") || outputDir.matches("^[A-Za-z]:.*")
                || outputDir.contains(".."))) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "outputDir 必须是相对工作区根的目录（禁止绝对路径与 ..）");
        }
        e.setOutputDir(outputDir);
        e.setUpdatedAt(Instant.now());
        return toView(repo.save(e));
    }

    /** CAP-73：读取实体（编排用）；无记录返回 null */
    public BuildConfigEntity entityOrNull(String projectId) {
        return repo.findByProjectId(projectId).orElse(null);
    }

    private BuildConfigView toView(BuildConfigEntity e) {
        return new BuildConfigView(e.getProjectId(), e.getExecutor(), e.getAgentNodeId(), e.getConcurrencyLimit(),
                e.getOutputDir());
    }
}
