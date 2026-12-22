package com.devmind.agent.controller;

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
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AgentNodeController#installScript}：双认证（节点 token 归属校验 / 登录态）、
 * 模板占位符全替换、ps1 带 BOM、入口地址推导（X-Forwarded-* 优先）。
 */
class AgentInstallScriptControllerTest {

    private final AgentNodeService nodeService = mock(AgentNodeService.class);
    private final InstallCaProvider installCaProvider = mock(InstallCaProvider.class);
    private final AgentNodeController ctl = new AgentNodeController(
            nodeService, mock(AgentConnectionRegistry.class), mock(RunnerPackageService.class),
            mock(AgentAuditLogService.class), mock(IdentityService.class), List.of(), installCaProvider);

    private static AgentNodeEntity node(long id) {
        AgentNodeEntity n = new AgentNodeEntity();
        n.setId(id);
        return n;
    }

    private static HttpServletRequest request(String scheme, String host) {
        HttpServletRequest req = mock(HttpServletRequest.class);
        when(req.getScheme()).thenReturn(scheme);
        when(req.getHeader("Host")).thenReturn(host);
        return req;
    }

    private static String body(ResponseEntity<byte[]> resp) {
        return new String(resp.getBody(), StandardCharsets.UTF_8);
    }

    @Test
    void windowsScriptWithTokenEmbeddedAndBom() {
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(7)));
        ResponseEntity<byte[]> resp = ctl.installScript(7L, "windows", "dmag_x",
                request("http", "dev.example.com:8080"));
        assertEquals(200, resp.getStatusCode().value());
        // UTF-8 BOM
        assertArrayEquals(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                new byte[]{resp.getBody()[0], resp.getBody()[1], resp.getBody()[2]});
        assertTrue(resp.getHeaders().getFirst("Content-Disposition").contains("install-runner.ps1"));
        String s = body(resp);
        assertTrue(s.contains("[string]$Token = 'dmag_x'"));
        assertTrue(s.contains("serverUrl = 'ws://dev.example.com:8080/ws/agent'"));
        assertFalse(s.contains("%DOWNLOAD_URL%"));
        assertTrue(s.contains("http://dev.example.com:8080/api/agent-nodes/runner-package/download"));
        assertTrue(s.contains("type=GO&os=windows&arch=$arch"));
        assertTrue(s.contains("New-Service") && s.contains("sc.exe failure"));
        assertTrue(s.contains("runner.json") && s.contains("runner.token"));
        assertTrue(s.contains("icacls.exe $tokenPath /inheritance:r"));
        // 私有 CA 显式配置，同时用于包下载和运行期 WSS；不再安装 Java/WinSW 或关闭 TLS 校验。
        assertTrue(s.contains("[string]$CAFile"));
        assertTrue(s.contains("--cacert") && s.contains("ca.pem"));
        assertFalse(s.contains("Resolve-Java"));
        assertFalse(s.contains("WinSW"));
        assertFalse(s.contains("ServerCertificateValidationCallback"));
        assertFalse(s.contains("%CA_B64%"));
    }

    @Test
    void linuxScriptHasSystemdServiceAndNoBom() {
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(7)));
        ResponseEntity<byte[]> resp = ctl.installScript(7L, "linux", "dmag_x",
                request("http", "dev.example.com"));
        assertArrayEquals(new byte[]{'#', '!', '/'},
                new byte[]{resp.getBody()[0], resp.getBody()[1], resp.getBody()[2]});
        String s = body(resp);
        assertTrue(s.contains("TOKEN=\"dmag_x\""));
        assertTrue(s.contains("systemctl") && s.contains("Environment=DEVMIND_RUNNER_SERVICE_NAME=devmind-agent"));
        assertTrue(s.contains("--no-service"));
        assertTrue(s.contains("type=GO&os=linux&arch=$ARCH"));
        assertTrue(s.contains("runner.json") && s.contains("runner.token"));
        // 私有 CA 显式配置；保留证书与主机名校验，不再写入 Java insecure=true。
        assertTrue(s.contains("--ca-file"));
        assertTrue(s.contains("--cacert") && s.contains("\"caFile\": \"ca.pem\""));
        assertFalse(s.contains("curl -fsSLk"));
        assertFalse(s.contains("insecure=true"));
        assertFalse(s.contains("resolve_java"));
        assertFalse(s.contains("%TOKEN%"));
        assertFalse(s.contains("%SERVER_URL%"));
        assertFalse(s.contains("%DOWNLOAD_URL%"));
        assertFalse(s.contains("%CA_B64%"));
    }

    @Test
    void honorsForwardedHeadersForWss() {
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(7)));
        HttpServletRequest req = request("http", "internal:8080");
        when(req.getHeader("X-Forwarded-Proto")).thenReturn("https");
        when(req.getHeader("X-Forwarded-Host")).thenReturn("dev.example.com, proxy.internal");
        String s = body(ctl.installScript(7L, "linux", "dmag_x", req));
        assertTrue(s.contains("\"serverUrl\": \"wss://dev.example.com/ws/agent\""));
        assertTrue(s.contains("https://dev.example.com/api/agent-nodes/runner-package/download"));
    }

    /** CAP-121 FR-11：wss 端点注入平台 CA（base64），脚本自动写 ca.pem 并用于下载与 runner.json。 */
    @Test
    void wssScriptEmbedsProvidedCa() {
        String pem = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIETEST\n-----END CERTIFICATE-----\n";
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(7)));
        when(installCaProvider.installCaPem()).thenReturn(Optional.of(pem));
        String b64 = Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));

        String linux = body(ctl.installScript(7L, "linux", "dmag_x", request("https", "dev.example.com")));
        assertTrue(linux.contains("CA_B64=\"" + b64 + "\""));
        assertTrue(linux.contains("base64 -d > \"$INSTALL_DIR/ca.pem\""));
        assertTrue(linux.contains("--cacert \"$INSTALL_DIR/ca.pem\""));
        assertFalse(linux.contains("%CA_B64%"));

        String win = body(ctl.installScript(7L, "windows", "dmag_x", request("https", "dev.example.com")));
        assertTrue(win.contains("FromBase64String('" + b64 + "')"));
        assertTrue(win.contains("--cacert $caPath"));
        assertFalse(win.contains("%CA_B64%"));
    }

    /** CAP-121 FR-11：纯 ws（无 TLS）不注入 CA，即使提供方有值。 */
    @Test
    void plainWsSkipsCaInjection() {
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(7)));
        when(installCaProvider.installCaPem()).thenReturn(Optional.of("-----BEGIN CERTIFICATE-----\nX\n-----END CERTIFICATE-----\n"));
        String s = body(ctl.installScript(7L, "linux", "dmag_x", request("http", "dev.example.com")));
        assertTrue(s.contains("CA_B64=\"\""));
        assertFalse(s.contains("%CA_B64%"));
    }

    @Test
    void rejectsTokenOfAnotherNode() {
        when(nodeService.resolveByToken("dmag_x")).thenReturn(Optional.of(node(8)));
        DevMindException e = assertThrows(DevMindException.class,
                () -> ctl.installScript(7L, "linux", "dmag_x", request("http", "h")));
        assertEquals(401, e.getErrorCode().getStatus());
    }

    @Test
    void rejectsBadTokenAndAnonymous() {
        when(nodeService.resolveByToken(any())).thenReturn(Optional.empty());
        DevMindException e = assertThrows(DevMindException.class,
                () -> ctl.installScript(7L, "linux", "bad", request("http", "h")));
        assertEquals(401, e.getErrorCode().getStatus());
        // 无 token 且无登录态（SecurityContext 为空）→ 401
        e = assertThrows(DevMindException.class,
                () -> ctl.installScript(7L, "linux", null, request("http", "h")));
        assertEquals(401, e.getErrorCode().getStatus());
    }

    @Test
    void rejectsUnknownOs() {
        DevMindException e = assertThrows(DevMindException.class,
                () -> ctl.installScript(7L, "macos", "dmag_x", request("http", "h")));
        assertEquals(400, e.getErrorCode().getStatus());
    }
}
