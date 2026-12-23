package com.devmind.agent.controller;

import com.devmind.agent.dto.RunnerConfigFieldView;
import com.devmind.agent.dto.RunnerConfigView;
import com.devmind.agent.model.AgentNodeEntity;
import com.devmind.agent.registry.AgentConnectionRegistry;
import com.devmind.agent.service.AgentAuditLogService;
import com.devmind.agent.service.AgentNodeService;
import com.devmind.agent.service.InstallCaProvider;
import com.devmind.agent.service.RunnerPackageService;
import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** CAP-126 GET /api/agent-nodes/{id}/runner-config：完整建议稿、27 字段说明、入口推导与审计。 */
class AgentRunnerConfigControllerTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final List<String> GO_SETTINGS_FIELDS = List.of(
            "serviceName", "serverUrl", "workspaceRoot", "worklogRoot", "projectPaths", "execAllowlist",
            "execShell", "terminalAllowlist", "terminalWriteAllowlist", "terminalAllowRedirect",
            "terminalTimeoutSec", "scanToolPaths", "workDir", "labels", "toolchainPaths",
            "toolchainRefreshMinutes", "buildGcHours", "gcDays", "worktreeGcDays", "gcInitialDelayMinutes",
            "gcIntervalMinutes", "claudePath", "claudeConfigDir", "tokenFile", "caFile", "logFile",
            "maxConcurrent");

    private final AgentNodeService nodeService = mock(AgentNodeService.class);
    private final AgentAuditLogService audit = mock(AgentAuditLogService.class);
    private final AgentNodeController ctl = new AgentNodeController(
            nodeService, mock(AgentConnectionRegistry.class), mock(RunnerPackageService.class),
            audit, mock(IdentityService.class), List.of(), mock(InstallCaProvider.class));

    private static HttpServletRequest request(String scheme, String host) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getScheme()).thenReturn(scheme);
        when(req.getHeader("Host")).thenReturn(host);
        return req;
    }

    private static AgentNodeEntity node(long id) {
        AgentNodeEntity n = new AgentNodeEntity();
        n.setId(id);
        n.setName("ubuntu-node");
        return n;
    }

    @Test
    void linuxConfigHasAllFieldsAndValidJson() {
        when(nodeService.require(7L)).thenReturn(node(7));
        RunnerConfigView v = ctl.runnerConfig(7L, "linux", request("http", "dev.example.com:8080"));
        assertEquals("linux", v.os());
        assertEquals("runner.json", v.fileName());
        assertEquals("ws://dev.example.com:8080/ws/agent", v.serverUrl());
        JsonNode tree = MAPPER.readTree(v.config());
        Set<String> actual = new LinkedHashSet<>();
        tree.properties().forEach(e -> actual.add(e.getKey()));
        assertEquals(new LinkedHashSet<>(GO_SETTINGS_FIELDS), actual);
        assertEquals("/bin/bash", tree.get("execShell").asText());
        assertEquals("", tree.get("caFile").asText());
        assertEquals(27, v.fields().size());
        List<String> names = v.fields().stream().map(RunnerConfigFieldView::name).toList();
        assertEquals(GO_SETTINGS_FIELDS, names);
        for (RunnerConfigFieldView f : v.fields()) {
            assertFalse(f.description().isBlank(), f.name());
            assertFalse(f.howToFill().isBlank(), f.name());
            assertFalse(f.example().isBlank(), f.name());
            assertFalse(f.generatedValue().isBlank(), f.name());
        }
        assertFalse(v.config().contains("dmag_"));
        verify(audit).record(any(AgentAuditLogService.Entry.class));
        assertTrue(v.notes().stream().anyMatch(n -> n.contains("v27")));
    }

    @Test
    void windowsConfigUsesGitBashAndWssCa() {
        when(nodeService.require(7L)).thenReturn(node(7));
        HttpServletRequest req = request("http", "internal:8080");
        when(req.getHeader("X-Forwarded-Proto")).thenReturn("https");
        when(req.getHeader("X-Forwarded-Host")).thenReturn("dev.example.com, proxy.internal");
        RunnerConfigView v = ctl.runnerConfig(7L, "Windows", req);
        assertEquals("windows", v.os());
        assertEquals("wss://dev.example.com/ws/agent", v.serverUrl());
        JsonNode tree = MAPPER.readTree(v.config());
        assertEquals("ca.pem", tree.get("caFile").asText());
        assertTrue(tree.get("execShell").asText().endsWith("bash.exe"));
        assertTrue(v.config().contains("caFile"));
        assertTrue(v.fields().stream().anyMatch(f -> f.name().equals("execShell")
                && f.generatedValue().contains("bash.exe")));
    }

    @Test
    void rejectsUnknownOsAndMissingNode() {
        DevMindException e = assertThrows(DevMindException.class,
                () -> ctl.runnerConfig(7L, "darwin", request("http", "h")));
        assertEquals(400, e.getErrorCode().getStatus());
        when(nodeService.require(8L)).thenThrow(
                new DevMindException(com.devmind.common.exception.ErrorCode.NOT_FOUND, "节点不存在"));
        e = assertThrows(DevMindException.class,
                () -> ctl.runnerConfig(8L, "linux", request("http", "h")));
        assertEquals(404, e.getErrorCode().getStatus());
    }
}
