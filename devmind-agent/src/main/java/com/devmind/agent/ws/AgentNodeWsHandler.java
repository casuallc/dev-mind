package com.devmind.agent.ws;

import com.devmind.agent.model.AgentAuditLogEntity;
import com.devmind.agent.model.AgentNodeEntity;
import com.devmind.agent.dto.AgentHelloMeta;
import com.devmind.agent.registry.AgentConnectionRegistry;
import com.devmind.agent.service.AgentAuditLogService;
import com.devmind.agent.service.AgentNodeService;
import com.devmind.common.agent.AgentEventFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * runner 接入端点：WS /ws/agent?token=...（/ws/** 在安全链 permitAll，节点用注册 token 自证）。
 *
 * <p>上行帧：hello{os,capabilities,version,activeSessions[]} / heartbeat /
 * event{sessionId,type,content,source,timestamp,payload} / exit{sessionId,code} /
 * launched{sessionId,ok,error}（launch ack）/ upgrade_ack{ok,reason,activeSessions}（FR-09 升级 ack）。</p>
 */
@Component
public class AgentNodeWsHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AgentNodeWsHandler.class);
    private static final String ATTR_NODE = "agentNode";

    private final AgentNodeService nodeService;
    private final AgentConnectionRegistry registry;
    private final AgentAuditLogService auditLogService;
    private final ObjectMapper mapper;
    /** CAP-65：节点断连时作废其未完成文件中转（临时文件清理） */
    private final org.springframework.beans.factory.ObjectProvider<com.devmind.agent.service.FileTransferStore> fileTransferStore;

    public AgentNodeWsHandler(AgentNodeService nodeService, AgentConnectionRegistry registry,
                              AgentAuditLogService auditLogService, ObjectMapper mapper,
                              org.springframework.beans.factory.ObjectProvider<com.devmind.agent.service.FileTransferStore> fileTransferStore) {
        this.nodeService = nodeService;
        this.registry = registry;
        this.auditLogService = auditLogService;
        this.mapper = mapper;
        this.fileTransferStore = fileTransferStore;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String token = UriComponentsBuilder.fromUri(session.getUri()).build()
                .getQueryParams().getFirst("token");
        var nodeOpt = nodeService.resolveByToken(token);
        if (nodeOpt.isEmpty()) {
            String remote = AgentAuditLogService.formatRemoteAddr(session.getRemoteAddress());
            log.warn("runner 接入被拒绝（token 无效或节点已禁用）: remote={}", remote);
            auditLogService.record(AgentAuditLogService.Entry.of(AgentAuditLogEntity.CAT_CONNECTION, "REJECT")
                    .remoteAddr(remote).result(AgentAuditLogEntity.RESULT_REJECTED)
                    .detail("token 无效或节点已禁用"));
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        AgentNodeEntity node = nodeOpt.get();
        session.getAttributes().put(ATTR_NODE, node);
        registry.onConnect(node, session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        AgentNodeEntity node = (AgentNodeEntity) session.getAttributes().get(ATTR_NODE);
        if (node == null) {
            return;
        }
        JsonNode frame;
        try {
            frame = mapper.readTree(message.getPayload());
        } catch (Exception e) {
            log.warn("runner 帧解析失败: node={} err={}", node.getId(), e.getMessage());
            return;
        }
        String type = frame.path("type").asText("");
        switch (type) {
            case "hello" -> {
                List<String> active = new ArrayList<>();
                JsonNode arr = frame.path("activeSessions");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        active.add(n.asText(""));
                    }
                }
                // CAP-34：workspaceBytes（FR-05）/ protocolVersion（FR-08）/ labels/toolchain（FR-07）
                // 均为可选字段，旧 runner 不上报即 null，落库不动旧值
                Long workspaceBytes = frame.has("workspaceBytes") && frame.path("workspaceBytes").isNumber()
                        ? frame.path("workspaceBytes").asLong() : null;
                Integer protocolVersion = frame.has("protocolVersion") && frame.path("protocolVersion").isNumber()
                        ? frame.path("protocolVersion").asInt() : null;
                // FR-07：labels 数组 → CSV 落库（D4：runner 仅配置非空时才带该字段，带上即覆盖服务端编辑值）；
                // toolchain 对象原样序列化为 JSON 串落库
                String labels = null;
                JsonNode labelsNode = frame.path("labels");
                if (labelsNode.isArray() && !labelsNode.isEmpty()) {
                    List<String> labelList = new ArrayList<>();
                    for (JsonNode n : labelsNode) {
                        String v = n.asText("").strip();
                        if (!v.isEmpty()) {
                            labelList.add(v);
                        }
                    }
                    if (!labelList.isEmpty()) {
                        labels = String.join(",", labelList);
                    }
                }
                String toolchainJson = null;
                JsonNode toolchainNode = frame.path("toolchain");
                if (toolchainNode.isObject() && !toolchainNode.isEmpty()) {
                    toolchainJson = toolchainNode.toString();
                }
                registry.onHello(node, new AgentHelloMeta(
                        frame.path("os").asText(null),
                        frame.path("capabilities").asText(null),
                        frame.path("version").asText(null),
                        workspaceBytes, protocolVersion, labels, toolchainJson,
                        // 运行身份（可选字段，旧 runner 不上报即 null，落库不动旧值）
                        frame.path("runUser").asText(null),
                        frame.path("serviceMode").asText(null),
                        frame.path("serviceName").asText(null),
                        frame.path("workDir").asText(null),
                        frame.path("runnerKind").asText(null),
                        frame.path("runnerArch").asText(null)), active);
            }
            case "heartbeat" -> {
                registry.touch(String.valueOf(node.getId()));
                nodeService.touchHeartbeat(node.getId());
                // FR-05：心跳携带的工作区占用落库（保鲜节点页展示）
                if (frame.has("workspaceBytes") && frame.path("workspaceBytes").isNumber()) {
                    nodeService.updateWorkspaceBytes(node.getId(), frame.path("workspaceBytes").asLong());
                }
                // CAP-106 FR-04：周期重探测有变化时心跳才带 toolchain，非空即覆盖落库
                // （与 hello 同一写入路径；旧 runner 不带 = 不动，协议向后兼容不 bump 版本）
                JsonNode hbToolchain = frame.path("toolchain");
                if (hbToolchain.isObject() && !hbToolchain.isEmpty()) {
                    nodeService.updateToolchain(node.getId(), hbToolchain.toString());
                }            }
            case "event" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = frame.has("payload")
                        ? mapper.convertValue(frame.path("payload"), Map.class) : Map.of();
                registry.onEvent(node, new AgentEventFrame(
                        frame.path("sessionId").asText(""),
                        frame.path("eventType").asText(""),
                        frame.path("content").asText(""),
                        frame.path("source").asText("stdout"),
                        frame.path("timestamp").asLong(System.currentTimeMillis()),
                        payload));
            }
            case "exit" -> registry.onExit(node, frame.path("sessionId").asText(""),
                    frame.path("code").asInt(-1));
            case "launched" -> registry.onLaunchAck(frame.path("sessionId").asText(""),
                    frame.path("ok").asBoolean(false), frame.path("error").asText(null));
            // CAP-36：exec 上行帧（exec_log 流式日志 / exec_exit 收口）
            case "exec_log" -> registry.onExecLog(String.valueOf(node.getId()),
                    frame.path("execId").asText(""), frame.path("stream").asText("stdout"),
                    frame.path("chunk").asText(""));
            case "exec_exit" -> registry.onExecExit(String.valueOf(node.getId()),
                    frame.path("execId").asText(""), frame.path("code").asInt(-1),
                    frame.path("timedOut").asBoolean(false), frame.path("error").asText(null));
            case "upgrade_ack" -> registry.onUpgradeAck(String.valueOf(node.getId()),
                    frame.path("ok").asBoolean(false), frame.path("reason").asText(null),
                    frame.path("activeSessions").asInt(0));
            // CAP-39：产出按需回传 ack
            case "output_collected" -> registry.onOutputCollectedAck(String.valueOf(node.getId()), frame.path("sessionId").asText(""),
                    frame.path("ok").asBoolean(false), frame.path("error").asText(null));
            // CAP-41 M3 worklog_push_ack：CAP-74 M3 起下发链路已下线，旧 runner 残留 ack 落 default debug 日志
            // CAP-42：固定工作区手动收口 ack
            case "workspace_finalize_ack" -> registry.onWorkspaceFinalizeAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("detail").asText(null), frame.path("error").asText(null));
            // CAP-42：删除会话释放固定工作区 ack
            case "workspace_release_ack" -> registry.onWorkspaceReleaseAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("detail").asText(null), frame.path("error").asText(null));
            // CAP-115：终端工作区物化 ack
            case "terminal_ws_prepare_ack" -> {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> repos = frame.has("repos")
                        ? mapper.convertValue(frame.path("repos"), List.class) : List.of();
                registry.onTerminalWsPrepareAck(String.valueOf(node.getId()),
                        frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                        frame.path("path").asText(null), frame.path("branch").asText(null),
                        repos, frame.path("error").asText(null));
            }
            // CAP-115 M2：终端工作区文件直写 ack
            case "workspace_file_write_ack" -> registry.onWorkspaceFileWriteAck(
                    String.valueOf(node.getId()), frame.path("requestId").asText(""),
                    frame.path("ok").asBoolean(false), frame.path("path").asText(null),
                    frame.path("sha").asText(null), frame.path("conflict").asBoolean(false),
                    frame.path("error").asText(null));
            // CAP-54：工作区 git 变更快照（瞬态旁路，registry 原样透传给 session/chat bridge）
            case "workspace_status" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> snapshot = frame.has("snapshot")
                        ? mapper.convertValue(frame.path("snapshot"), Map.class) : Map.of();
                registry.onWorkspaceStatus(node, frame.path("sessionId").asText(""), snapshot);
            }
            // CAP-54：工作区只读查询 ack
            case "workspace_query_ack" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = frame.has("payload")
                        ? mapper.convertValue(frame.path("payload"), Map.class) : Map.of();
                registry.onWorkspaceQueryAck(String.valueOf(node.getId()),
                        frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                        payload, frame.path("error").asText(null));
            }
            // CAP-57：受管进程操作 ack
            case "proc_ack" -> registry.onProcAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("action").asText(""), frame.path("status").asText(""),
                    frame.has("pid") ? frame.path("pid").asLong() : null,
                    frame.path("error").asText(null), frame.path("detail").asText(null));
            // CAP-57：安装包分发 ack
            case "pkg_ack" -> registry.onPkgAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("installDir").asText(""), frame.path("error").asText(null));
            // CAP-58：终端单条命令执行 ack（CAP-59 增 cancelled 可选字段）
            case "terminal_exec_ack" -> registry.onTerminalExecAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("exitCode").asInt(-1), frame.path("stdout").asText(""),
                    frame.path("stderr").asText(""), frame.path("cwd").asText(null),
                    frame.path("timedOut").asBoolean(false), frame.path("cancelled").asBoolean(false),
                    frame.path("error").asText(null));
            // CAP-65：节点文件操作 ack（payload 结构随 op 各异，原样透传）
            case "file_ack" -> {
                @SuppressWarnings("unchecked")
                Map<String, Object> payload = frame.has("payload")
                        ? mapper.convertValue(frame.path("payload"), Map.class) : Map.of();
                registry.onFileAck(String.valueOf(node.getId()),
                        frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                        payload, frame.path("error").asText(null));
            }
            // CAP-73：验证链上行帧（verify_log 进度行 / verify_ack 收口，三类指令共用）
            case "verify_log" -> registry.onVerifyLog(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("chunk").asText(""));
            case "verify_ack" -> registry.onVerifyAck(String.valueOf(node.getId()),
                    frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                    frame.path("error").asText(null),
                    frame.has("fileCount") && frame.path("fileCount").isNumber()
                            ? frame.path("fileCount").asInt() : null,
                    frame.has("filesChanged") && frame.path("filesChanged").isNumber()
                            ? frame.path("filesChanged").asInt() : null);
            // CAP-59：终端 Tab 补全 ack
            case "terminal_complete_ack" -> {
                List<String> candidates = new ArrayList<>();
                JsonNode arr = frame.path("candidates");
                if (arr.isArray()) {
                    for (JsonNode n : arr) {
                        candidates.add(n.asText(""));
                    }
                }
                registry.onTerminalCompleteAck(String.valueOf(node.getId()),
                        frame.path("requestId").asText(""), frame.path("ok").asBoolean(false),
                        frame.path("word").asText(""), candidates,
                        frame.path("error").asText(null));
            }
            default -> log.debug("未知 runner 帧类型: {}", type);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        AgentNodeEntity node = (AgentNodeEntity) session.getAttributes().get(ATTR_NODE);
        if (node != null) {
            registry.onDisconnect(node, session);
            // CAP-65：作废该节点未完成的中转（临时文件用后即删兜底之外的断连兜底）
            fileTransferStore.ifAvailable(s -> s.onNodeDisconnect(String.valueOf(node.getId())));
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.debug("runner 连接传输异常: err={}", exception.getMessage());
        session.close(CloseStatus.SERVER_ERROR);
    }
}
