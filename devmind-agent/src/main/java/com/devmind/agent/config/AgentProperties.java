package com.devmind.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * devmind.agent.* — 远程节点接入配置（CAP-21）。
 */
@ConfigurationProperties(prefix = "devmind.agent")
public class AgentProperties {

    /** 心跳超时（毫秒）：超过未收到任何帧（含 heartbeat）则判 OFFLINE */
    private long heartbeatTimeoutMs = 45_000;
    /** launch 指令等待 runner ack 的超时（毫秒） */
    private long launchAckTimeoutMs = 15_000;
    /** 离线巡检周期（毫秒） */
    private long watchdogMs = 15_000;
    /** upgrade 指令等待 runner ack 的超时（毫秒，覆盖 runner 侧下载+校验全程） */
    private long upgradeAckTimeoutMs = 120_000;
    /** runner 包托管目录（相对应用工作目录，与 H2 data/ 同根） */
    private String runnerPackageDir = "data/agent-runner";
    /** CAP-65：文件中转临时目录（相对应用工作目录；上传暂存 + 下载落盘，用后即删 + 过期 GC） */
    private String fileTransferDir = "data/file-transfers";
    /** CAP-65：中转临时文件过期时间（毫秒），超时未完成的传输由 GC 清理 */
    private long fileTransferExpireMs = 600_000;
    /** CAP-71：审计日志保留天数（默认半年，到期由清理任务硬删） */
    private int auditRetentionDays = 180;
    /**
     * CAP-121 FR-11：安装脚本内置 CA 的显式 PEM 路径（相对应用工作目录或绝对路径）。
     * 反代终止 TLS 等服务端拿不到真实证书链的场景由运维指向代理 CA；留空则尝试从
     * server.ssl.key-store 导出自签/私有链，公开 CA 与纯 HTTP 不注入。
     */
    private String installCaFile;

    public long getHeartbeatTimeoutMs() { return heartbeatTimeoutMs; }
    public void setHeartbeatTimeoutMs(long heartbeatTimeoutMs) { this.heartbeatTimeoutMs = heartbeatTimeoutMs; }
    public long getLaunchAckTimeoutMs() { return launchAckTimeoutMs; }
    public void setLaunchAckTimeoutMs(long launchAckTimeoutMs) { this.launchAckTimeoutMs = launchAckTimeoutMs; }
    public long getWatchdogMs() { return watchdogMs; }
    public void setWatchdogMs(long watchdogMs) { this.watchdogMs = watchdogMs; }
    public long getUpgradeAckTimeoutMs() { return upgradeAckTimeoutMs; }
    public void setUpgradeAckTimeoutMs(long upgradeAckTimeoutMs) { this.upgradeAckTimeoutMs = upgradeAckTimeoutMs; }
    public String getRunnerPackageDir() { return runnerPackageDir; }
    public void setRunnerPackageDir(String runnerPackageDir) { this.runnerPackageDir = runnerPackageDir; }
    public String getFileTransferDir() { return fileTransferDir; }
    public void setFileTransferDir(String fileTransferDir) { this.fileTransferDir = fileTransferDir; }
    public long getFileTransferExpireMs() { return fileTransferExpireMs; }
    public void setFileTransferExpireMs(long fileTransferExpireMs) { this.fileTransferExpireMs = fileTransferExpireMs; }
    public int getAuditRetentionDays() { return auditRetentionDays; }
    public void setAuditRetentionDays(int auditRetentionDays) { this.auditRetentionDays = auditRetentionDays; }
    public String getInstallCaFile() { return installCaFile; }
    public void setInstallCaFile(String installCaFile) { this.installCaFile = installCaFile; }
}
