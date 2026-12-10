package com.devmind.agent.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.ColumnDefault;

import java.time.Instant;

/**
 * agent_nodes 表：远程执行节点（CAP-21）。token 只存 SHA-256 哈希，明文仅创建时返回一次。
 */
@Entity
@Table(name = "agent_nodes")
public class AgentNodeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true, length = 128)
    private String name;

    @Column(name = "token_hash", nullable = false, unique = true, length = 64)
    private String tokenHash;

    /** ONLINE / OFFLINE / DISABLED */
    @Column(length = 16)
    private String status;

    /** 节点操作系统（runner hello 上报，如 "Windows 11 / amd64"） */
    @Column(length = 128)
    private String os;

    /** 标签（逗号分隔，调度预留） */
    @Column(length = 512)
    private String labels;

    /** CAP-43：节点外网代理地址（http(s)://host:port，无 userinfo；空 = 未配置） */
    @Column(name = "proxy_url", length = 512)
    private String proxyUrl;

    /** CAP-43：代理生效范围 CSV（子集 git/claude/exec；配了代理但空 = 默认 git） */
    @Column(name = "proxy_scopes", length = 64)
    private String proxyScopes;

    /** CAP-65：文件访问根目录白名单（JSON 数组串，元素为节点侧绝对路径；null/空 = 文件浏览不可用） */
    @Column(name = "file_roots", length = 4096)
    private String fileRoots;

    /** 可用 agent 种类（逗号分隔，如 "claude"） */
    @Column(length = 256)
    private String capabilities;

    @Column(name = "runner_version", length = 64)
    private String runnerVersion;

    /** CAP-121：go；null = 旧 Java/未识别 runner。 */
    @Column(name = "runner_kind", length = 16)
    private String runnerKind;

    /** CAP-121：Go runtime.GOARCH（amd64/arm64）。 */
    @Column(name = "runner_arch", length = 16)
    private String runnerArch;

    /** CAP-34 FR-05：工作区磁盘占用字节数（hello/heartbeat 上报，旧 runner 无此字段保持 null） */
    @Column(name = "workspace_bytes")
    private Long workspaceBytes;

    /** CAP-34 FR-08：WS 协议版本（hello 上报；老 runner 未上报保持 null，按 v1 对待） */
    @Column(name = "protocol_version")
    private Integer protocolVersion;

    /** CAP-34 FR-07：探测到的工具链（JSON 对象串，如 {"java":"21.0.2","git":"2.47"}；未上报为 null） */
    @Column(length = 2048)
    private String toolchain;

    /** CAP-106 FR-01：节点级环境变量（JSON 对象串 {"KEY":"VALUE"}；null = 未配置。
     *  明文落库明文展示，禁存密钥；执行下发时作 env 合并最低优先基底） */
    @Column(name = "env_json", length = 8192)
    private String envJson;

    @Column(name = "last_heartbeat_at")
    private Instant lastHeartbeatAt;

    /** runner 运行身份：节点侧 OS 用户（hello 上报的 whoami 结果，如 "NT AUTHORITY\SYSTEM" / "root"） */
    @Column(name = "run_user", length = 128)
    private String runUser;

    /** runner 托管形态：windows-service / systemd / process（裸进程或未知） */
    @Column(name = "service_mode", length = 32)
    private String serviceMode;

    /** 服务名（Windows 服务 / systemd unit；未上报为 null，引导命令用占位符） */
    @Column(name = "service_name", length = 128)
    private String serviceName;

    /** runner 进程工作目录（引导命令预填路径用） */
    @Column(name = "work_dir", length = 512)
    private String workDir;

    /** 最近一次接入的远端地址（IP:端口，WS 连接建立时记录，离线后保留便于排查来源） */
    @Column(name = "remote_addr", length = 64)
    private String remoteAddr;

    /** 平台默认执行节点（全平台至多一个）：会话与项目均未指定节点时回落到此（FR-03） */
    @Column(name = "is_default", nullable = false)
    @ColumnDefault("false")
    private boolean isDefault;

    @Column(name = "created_at")
    private Instant createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getTokenHash() { return tokenHash; }
    public void setTokenHash(String tokenHash) { this.tokenHash = tokenHash; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getOs() { return os; }
    public void setOs(String os) { this.os = os; }
    public String getLabels() { return labels; }
    public void setLabels(String labels) { this.labels = labels; }
    public String getProxyUrl() { return proxyUrl; }
    public void setProxyUrl(String proxyUrl) { this.proxyUrl = proxyUrl; }
    public String getProxyScopes() { return proxyScopes; }
    public void setProxyScopes(String proxyScopes) { this.proxyScopes = proxyScopes; }
    public String getFileRoots() { return fileRoots; }
    public void setFileRoots(String fileRoots) { this.fileRoots = fileRoots; }
    public String getCapabilities() { return capabilities; }
    public void setCapabilities(String capabilities) { this.capabilities = capabilities; }
    public String getRunnerVersion() { return runnerVersion; }
    public void setRunnerVersion(String runnerVersion) { this.runnerVersion = runnerVersion; }
    public String getRunnerKind() { return runnerKind; }
    public void setRunnerKind(String runnerKind) { this.runnerKind = runnerKind; }
    public String getRunnerArch() { return runnerArch; }
    public void setRunnerArch(String runnerArch) { this.runnerArch = runnerArch; }
    public Long getWorkspaceBytes() { return workspaceBytes; }
    public void setWorkspaceBytes(Long workspaceBytes) { this.workspaceBytes = workspaceBytes; }
    public Integer getProtocolVersion() { return protocolVersion; }
    public void setProtocolVersion(Integer protocolVersion) { this.protocolVersion = protocolVersion; }
    public String getToolchain() { return toolchain; }
    public void setToolchain(String toolchain) { this.toolchain = toolchain; }
    public String getEnvJson() { return envJson; }
    public void setEnvJson(String envJson) { this.envJson = envJson; }
    public Instant getLastHeartbeatAt() { return lastHeartbeatAt; }
    public void setLastHeartbeatAt(Instant lastHeartbeatAt) { this.lastHeartbeatAt = lastHeartbeatAt; }
    public String getRunUser() { return runUser; }
    public void setRunUser(String runUser) { this.runUser = runUser; }
    public String getServiceMode() { return serviceMode; }
    public void setServiceMode(String serviceMode) { this.serviceMode = serviceMode; }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
    public String getWorkDir() { return workDir; }
    public void setWorkDir(String workDir) { this.workDir = workDir; }
    public String getRemoteAddr() { return remoteAddr; }
    public void setRemoteAddr(String remoteAddr) { this.remoteAddr = remoteAddr; }
    public boolean isDefault() { return isDefault; }
    public void setDefault(boolean isDefault) { this.isDefault = isDefault; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
}
