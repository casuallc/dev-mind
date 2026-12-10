package com.devmind.agent.service;

import com.devmind.agent.dto.AgentHelloMeta;
import com.devmind.agent.dto.AgentNodeView;
import com.devmind.agent.dto.CreateAgentNodeRequest;
import com.devmind.agent.dto.IssuedNodeView;
import com.devmind.agent.model.AgentNodeEntity;
import com.devmind.agent.repo.AgentNodeRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * CAP-21 节点管理：注册 token 签发（只显一次，库存 SHA-256）、启停删、在线状态与心跳落库。
 * 连接生命周期（WS 进出）由 AgentConnectionRegistry 回调本类。
 */
@Service
public class AgentNodeService {

    private static final Logger log = LoggerFactory.getLogger(AgentNodeService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final String STATUS_ONLINE = "ONLINE";
    public static final String STATUS_OFFLINE = "OFFLINE";
    public static final String STATUS_DISABLED = "DISABLED";

    private final AgentNodeRepository repo;

    public AgentNodeService(AgentNodeRepository repo) {
        this.repo = repo;
    }

    /** 创建节点并签发注册 token（明文仅此一次）。 */
    public IssuedNodeView create(CreateAgentNodeRequest req) {
        if (repo.existsByName(req.name().strip())) {
            throw new DevMindException(ErrorCode.CONFLICT, "节点名已存在: " + req.name());
        }
        AgentNodeEntity e = new AgentNodeEntity();
        e.setName(req.name().strip());
        e.setLabels(req.labels());
        e.setStatus(STATUS_OFFLINE);
        e.setCreatedAt(Instant.now());
        String token = generateToken();
        e.setTokenHash(hash(token));
        return new IssuedNodeView(AgentNodeView.from(repo.save(e)), token);
    }

    public List<AgentNodeView> list() {
        return repo.findAll(Sort.by(Sort.Direction.DESC, "createdAt")).stream()
                .map(AgentNodeView::from).toList();
    }

    public AgentNodeView setDisabled(Long id, boolean disabled) {
        AgentNodeEntity e = require(id);
        // 启用后状态回到 OFFLINE，等 runner 重连翻 ONLINE
        e.setStatus(disabled ? STATUS_DISABLED : STATUS_OFFLINE);
        if (disabled) {
            e.setDefault(false); // 禁用即摘除平台默认标记，避免会话调度落到不可用节点
        }
        return AgentNodeView.from(repo.save(e));
    }

    /**
     * 设为/取消平台默认执行节点（FR-03）：设定时清除其他节点标记，全平台至多一个。
     * 会话与项目均未指定节点时调度到平台默认节点；无平台默认则回落本机。
     */
    public AgentNodeView setDefault(Long id, boolean isDefault) {
        AgentNodeEntity e = require(id);
        if (isDefault && STATUS_DISABLED.equals(e.getStatus())) {
            throw new DevMindException(ErrorCode.CONFLICT, "节点已禁用，不能设为默认: " + e.getName());
        }
        if (isDefault) {
            for (AgentNodeEntity other : repo.findByIsDefaultTrue()) {
                if (!other.getId().equals(id)) {
                    other.setDefault(false);
                    repo.save(other);
                }
            }
        }
        e.setDefault(isDefault);
        return AgentNodeView.from(repo.save(e));
    }

    /** 平台默认执行节点 id（无默认 = null）：会话调度优先级的最终远程兜底。 */
    public String defaultNodeId() {
        return repo.findByIsDefaultTrue().stream().findFirst()
                .map(n -> String.valueOf(n.getId())).orElse(null);
    }

    public void delete(Long id) {
        repo.delete(require(id));
    }

    /** runner 接入认证：token 解析节点；DISABLED 拒绝。 */
    public Optional<AgentNodeEntity> resolveByToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return repo.findByTokenHash(hash(token.strip()))
                .filter(e -> !STATUS_DISABLED.equals(e.getStatus()));
    }

    public AgentNodeEntity require(Long id) {
        return repo.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "节点不存在: " + id));
    }

    /** CAP-80 M4：登记存在性探测（任务指定执行节点的创建期校验用，不查在线性）。 */
    public boolean exists(Long id) {
        return id != null && repo.existsById(id);
    }

    /** 连接建立：ONLINE + 心跳时间戳 + 远端地址（IP:端口）。 */
    public void markOnline(Long id, String remoteAddr) {
        repo.findById(id).ifPresent(e -> {
            e.setStatus(STATUS_ONLINE);
            e.setLastHeartbeatAt(Instant.now());
            if (remoteAddr != null && !remoteAddr.isBlank()) {
                e.setRemoteAddr(remoteAddr);
            }
            repo.save(e);
        });
    }

    /** hello 帧：更新节点元数据（meta 各字段可空 = 旧 runner 未上报，不动旧值）。 */
    public void updateMeta(Long id, AgentHelloMeta meta) {
        repo.findById(id).ifPresent(e -> {
            if (meta.os() != null && !meta.os().isBlank()) {
                e.setOs(meta.os());
            }
            if (meta.capabilities() != null) {
                e.setCapabilities(meta.capabilities());
            }
            if (meta.runnerVersion() != null) {
                e.setRunnerVersion(meta.runnerVersion());
            }
            if (meta.runnerKind() != null && !meta.runnerKind().isBlank()) {
                e.setRunnerKind(meta.runnerKind().toLowerCase(java.util.Locale.ROOT));
            }
            if (meta.runnerArch() != null && !meta.runnerArch().isBlank()) {
                e.setRunnerArch(meta.runnerArch().toLowerCase(java.util.Locale.ROOT));
            }
            if (meta.workspaceBytes() != null) {
                e.setWorkspaceBytes(meta.workspaceBytes());
            }
            if (meta.protocolVersion() != null) {
                e.setProtocolVersion(meta.protocolVersion());
            }
            // FR-07 D4：runner 配置 labels 非空时 hello 才带 → 带上即覆盖服务端编辑值；
            // runner 未配置（hello 无此字段 = null）不动服务端编辑值
            if (meta.labels() != null) {
                e.setLabels(meta.labels());
            }
            if (meta.toolchainJson() != null) {
                e.setToolchain(meta.toolchainJson());
            }
            // 运行身份：空串按未上报对待（不动旧值）
            if (meta.runUser() != null && !meta.runUser().isBlank()) {
                e.setRunUser(meta.runUser());
            }
            if (meta.serviceMode() != null && !meta.serviceMode().isBlank()) {
                e.setServiceMode(meta.serviceMode());
            }
            if (meta.serviceName() != null && !meta.serviceName().isBlank()) {
                e.setServiceName(meta.serviceName());
            }
            if (meta.workDir() != null && !meta.workDir().isBlank()) {
                e.setWorkDir(meta.workDir());
            }
            e.setLastHeartbeatAt(Instant.now());
            repo.save(e);
        });
    }

    /** FR-05：心跳帧携带的工作区占用落库（心跳不带其他元数据）。 */
    public void updateWorkspaceBytes(Long id, Long workspaceBytes) {
        if (workspaceBytes == null) {
            return;
        }
        repo.findById(id).ifPresent(e -> {
            e.setWorkspaceBytes(workspaceBytes);
            repo.save(e);
        });
    }

    /** FR-07：服务端编辑节点标签（CSV；null/空白 = 清空）。runner 配置非空 labels 时 hello 会覆盖此值。 */
    public AgentNodeView updateLabels(Long id, String labels) {
        AgentNodeEntity e = require(id);
        String v = labels == null ? null : labels.strip();
        e.setLabels(v == null || v.isEmpty() ? null : v);
        return AgentNodeView.from(repo.save(e));
    }

    /** CAP-43 代理 scope 白名单（CSV 存储）。 */
    public static final List<String> PROXY_SCOPES = List.of("git", "claude", "exec");

    /**
     * CAP-43：编辑节点（labels + 外网代理）。proxyUrl 仅 http(s)://host:port、禁 userinfo
     * （凭证不落库）；空串 = 清空关闭。proxyScopes 为空且配了代理 = 默认 git。
     * 注意：req 各字段均为全量语义（非 null 即覆盖），前端提交时带上全部当前值。
     */
    public AgentNodeView update(Long id, com.devmind.agent.dto.UpdateAgentNodeRequest req) {
        AgentNodeEntity e = require(id);
        if (req.labels() != null) {
            String v = req.labels().strip();
            e.setLabels(v.isEmpty() ? null : v);
        }
        if (req.proxyUrl() != null) {
            String url = req.proxyUrl().strip();
            if (url.isEmpty()) {
                e.setProxyUrl(null);
                e.setProxyScopes(null);
            } else {
                e.setProxyUrl(validateProxyUrl(url));
                e.setProxyScopes(normalizeProxyScopes(req.proxyScopes()));
            }
        } else if (req.proxyScopes() != null && e.getProxyUrl() != null) {
            e.setProxyScopes(normalizeProxyScopes(req.proxyScopes()));
        }
        // CAP-65：fileRoots 全量语义——null = 不动，空数组 = 清空（文件浏览不可用）；保存即时生效
        // （下一个 file 帧即携带新白名单，无需 runner 重启）
        if (req.fileRoots() != null) {
            e.setFileRoots(AgentFileRoots.toJson(AgentFileRoots.validate(req.fileRoots())));
        }
        // CAP-106 FR-01：env 全量语义——null = 不动，空对象 = 清空；明文落库禁存密钥
        if (req.env() != null) {
            e.setEnvJson(AgentNodeEnv.toJson(AgentNodeEnv.validate(req.env())));
        }
        return AgentNodeView.from(repo.save(e));
    }

    /** CAP-106 FR-01：节点级环境变量（解析后 Map；未配置/坏数据 = 空表）。下发合并基底用。 */
    public java.util.Map<String, String> nodeEnv(Long id) {
        return repo.findById(id).map(e -> AgentNodeEnv.parse(e.getEnvJson())).orElse(java.util.Map.of());
    }

    /** CAP-106 FR-04：heartbeat 帧携带的 toolchain 覆盖落库（与 hello 同一写入路径；
     * 非空才覆盖，老 runner 心跳不带 = 不动）。 */
    public void updateToolchain(Long id, String toolchainJson) {
        if (toolchainJson == null || toolchainJson.isBlank()) {
            return;
        }
        repo.findById(id).ifPresent(e -> {
            e.setToolchain(toolchainJson);
            repo.save(e);
        });
    }

    /** 代理 URL 校验：仅 http/https、host 非空、禁 userinfo（密钥不入库）。合法返回原串。 */
    private static String validateProxyUrl(String url) {
        java.net.URI uri;
        try {
            uri = new java.net.URI(url);
        } catch (java.net.URISyntaxException ex) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "代理地址无法解析: " + url);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "代理地址仅支持 http/https: " + url);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "代理地址缺少主机: " + url);
        }
        if (uri.getUserInfo() != null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "代理地址不支持内嵌账号密码（userinfo 不落库）；请使用无认证代理");
        }
        return url;
    }

    /** scope 归一化：白名单过滤 + 保序 CSV；空（null/空白/过滤后空）= 默认 git。 */
    private static String normalizeProxyScopes(String scopes) {
        if (scopes == null || scopes.isBlank()) {
            return "git";
        }
        List<String> valid = List.of(scopes.split(",")).stream()
                .map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
        for (String s : valid) {
            if (!PROXY_SCOPES.contains(s)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "未知代理生效范围: " + s + "（可选 " + String.join("/", PROXY_SCOPES) + "）");
            }
        }
        return valid.isEmpty() ? "git" : String.join(",", valid);
    }

    /** FR-07 标签调度：节点标签是否覆盖全部 required（required 空 = 恒 true；节点不存在 = false）。 */
    public boolean nodeMatchesLabels(String nodeId, List<String> requiredLabels) {
        if (requiredLabels == null || requiredLabels.isEmpty()) {
            return true;
        }
        try {
            return repo.findById(Long.parseLong(nodeId))
                    .map(e -> labelsCover(e.getLabels(), requiredLabels))
                    .orElse(false);
        } catch (NumberFormatException ex) {
            return false;
        }
    }

    /** FR-07 标签调度：在线且标签覆盖全部 required 的节点（按 id 升序，取第一个即可）。 */
    public List<AgentNodeEntity> onlineMatching(List<String> requiredLabels) {
        return repo.findAll().stream()
                .filter(e -> STATUS_ONLINE.equals(e.getStatus()))
                .filter(e -> labelsCover(e.getLabels(), requiredLabels))
                .sorted(java.util.Comparator.comparing(AgentNodeEntity::getId))
                .toList();
    }

    /** CAP-104 M3：在线且同时满足标签/能力要求的节点（空条件不限制；按 id 升序）。 */
    public List<AgentNodeEntity> onlineNodesMatching(List<String> requiredLabels,
                                                    List<String> requiredCapabilities) {
        return repo.findAll().stream()
                .filter(e -> STATUS_ONLINE.equals(e.getStatus()))
                .filter(e -> labelsCover(e.getLabels(), requiredLabels))
                .filter(e -> csvCovers(e.getCapabilities(), requiredCapabilities))
                .sorted(java.util.Comparator.comparing(AgentNodeEntity::getId))
                .toList();
    }

    /** CSV 能力覆盖判定（语义同 labels：required 每项都必须在节点 CSV 中）。 */
    static boolean csvCovers(String nodeCsv, List<String> required) {
        if (required == null || required.isEmpty()) {
            return true;
        }
        if (nodeCsv == null || nodeCsv.isBlank()) {
            return false;
        }
        java.util.Set<String> have = java.util.Arrays.stream(nodeCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
        return required.stream().map(String::strip).filter(s -> !s.isEmpty()).allMatch(have::contains);
    }

    /** CSV 标签覆盖判定：required 中每个标签都在节点 CSV 标签集合内（大小写敏感，去空白）。 */
    static boolean labelsCover(String nodeLabelsCsv, List<String> requiredLabels) {
        if (requiredLabels == null || requiredLabels.isEmpty()) {
            return true;
        }
        if (nodeLabelsCsv == null || nodeLabelsCsv.isBlank()) {
            return false;
        }
        java.util.Set<String> have = java.util.Arrays.stream(nodeLabelsCsv.split(","))
                .map(String::strip).filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
        return requiredLabels.stream().map(String::strip).filter(s -> !s.isEmpty()).allMatch(have::contains);
    }

    public void touchHeartbeat(Long id) {
        repo.findById(id).ifPresent(e -> {
            e.setLastHeartbeatAt(Instant.now());
            repo.save(e);
        });
    }

    public void markOffline(Long id) {
        repo.findById(id).ifPresent(e -> {
            if (!STATUS_DISABLED.equals(e.getStatus())) {
                e.setStatus(STATUS_OFFLINE);
                repo.save(e);
            }
        });
    }

    private static String generateToken() {
        byte[] buf = new byte[24];
        RANDOM.nextBytes(buf);
        return "dmag_" + HexFormat.of().formatHex(buf);
    }

    private static String hash(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
