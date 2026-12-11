package com.devmind.knowledge.plugin;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * LinkFetchPlugin：JDK HttpServer 实测——HTML 转换、ETag 修订、重定向链复验
 * （scheme/主机清单）、游标语义、内容类型与 2MB 上限逐项预失败。
 */
class LinkFetchPluginTest {

    private static final String PAGE_HTML = """
            <html><head><title>E2E 指南</title></head><body>
            <h1>概述</h1><ul><li>要点一</li></ul>
            <p>参考 <a href="/runbook">手册</a></p></body></html>
            """;

    private static HttpServer server;
    private static String base;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/guide", ex -> respond(ex, 200, "text/html; charset=utf-8",
                PAGE_HTML, Map.of("ETag", "\"v1\"")));
        server.createContext("/runbook", ex -> respond(ex, 200, "text/plain",
                "纯文本手册内容\n第二行", Map.of()));
        server.createContext("/jump", ex -> redirect(ex, "/guide"));
        server.createContext("/jump-chain", ex -> redirect(ex, "/jump"));
        server.createContext("/jump-file", ex -> redirect(ex, "file:///etc/passwd"));
        server.createContext("/jump-foreign", ex -> redirect(ex, "http://example.com/blocked"));
        server.createContext("/jump-loop", ex -> redirect(ex, "/jump-loop"));
        server.createContext("/bin", ex -> respond(ex, 200, "application/octet-stream",
                "binary", Map.of()));
        server.createContext("/empty", ex -> respond(ex, 200, "text/html",
                "<html><body><script>only();</script></body></html>", Map.of()));
        server.createContext("/big", ex -> respond(ex, 200, "text/plain",
                "x".repeat(LinkFetchPlugin.MAX_BODY_BYTES + 64), Map.of()));
        server.createContext("/auth", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            respond(ex, auth != null && auth.equals("Bearer s3cret") ? 200 : 401,
                    "text/plain", "authed", Map.of());
        });
        server.createContext("/jump-auth", ex -> redirect(ex, "/auth"));
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterAll
    static void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private final LinkFetchPlugin plugin = new LinkFetchPlugin();

    @Test
    void collectConvertsHtmlAndCarriesEtagRevision() {
        CollectionContracts.CollectResult result =
                plugin.collect(config(base + "/guide", "127.0.0.1"), null, 10);
        assertFalse(result.hasMore());
        assertEquals(1, result.items().size());
        CollectionContracts.CollectItem item = result.items().get(0);
        assertNull(item.preFailure());
        assertEquals(base + "/guide", item.sourceRecordId());
        assertEquals("E2E 指南", item.title());
        assertEquals("v1", item.sourceRevision());
        assertEquals("MD", item.format());
        assertTrue(item.textContent().contains("# 概述"));
        assertTrue(item.textContent().contains("- 要点一"));
        assertTrue(item.textContent().contains("[手册](/runbook)"));
        assertEquals(base + "/guide", item.sourceUrl());
        assertEquals(base + "/guide", item.cursorAfter());
    }

    @Test
    void collectFollowsRedirectChainAndRecordsFinalUrl() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/jump-chain", "127.0.0.1"), null, 10)
                        .items().get(0);
        assertNull(item.preFailure());
        assertEquals(base + "/jump-chain", item.sourceRecordId());
        assertEquals(base + "/guide", item.sourceUrl());
        assertEquals("v1", item.sourceRevision());
    }

    @Test
    void collectRejectsRedirectToFileScheme() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/jump-file", ""), null, 10).items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("http/https"));
    }

    @Test
    void collectRejectsRedirectToHostOutsideAllowList() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/jump-foreign", "127.0.0.1"), null, 10)
                        .items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("不在允许清单"));
    }

    @Test
    void collectRejectsRedirectLoopBeyondCap() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/jump-loop", ""), null, 10).items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("重定向超过"));
    }

    @Test
    void collectPassesPlainTextThrough() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/runbook", ""), null, 10).items().get(0);
        assertNull(item.preFailure());
        assertEquals("纯文本手册内容\n第二行", item.textContent());
        assertNull(item.sourceRevision());
    }

    @Test
    void collectRecordsUnsupportedContentTypeAsPreFailure() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/bin", ""), null, 10).items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("不支持的内容类型"));
    }

    @Test
    void collectRecordsOversizePageAsPreFailure() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/big", ""), null, 10).items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("上限"));
    }

    @Test
    void collectRecordsEmptyPageAsPreFailure() {
        CollectionContracts.CollectItem item =
                plugin.collect(config(base + "/empty", ""), null, 10).items().get(0);
        assertNotNull(item.preFailure());
        assertTrue(item.preFailure().contains("无可提取正文"));
    }

    @Test
    void collectResumesFromSeedUrlCursor() {
        Map<String, String> config = config(
                base + "/guide\n" + base + "/runbook\n" + base + "/auth", "");
        CollectionContracts.CollectResult result =
                plugin.collect(config, base + "/guide", 10);
        assertEquals(2, result.items().size());
        assertEquals(base + "/runbook", result.items().get(0).sourceRecordId());
        assertFalse(result.hasMore());
    }

    @Test
    void collectFallsBackToFullReplayWhenCursorSeedRemoved() {
        CollectionContracts.CollectResult result =
                plugin.collect(config(base + "/runbook", ""), base + "/guide", 10);
        assertEquals(1, result.items().size());
        assertEquals(base + "/runbook", result.items().get(0).sourceRecordId());
    }

    @Test
    void collectSendsBearerToken() {
        CollectionContracts.CollectItem item = plugin.collect(
                Map.of("seedUrls", base + "/jump-auth", "token", "s3cret"), null, 10)
                .items().get(0);
        assertNull(item.preFailure());
        assertEquals("authed", item.textContent());
    }

    @Test
    void collectDropsBearerTokenOnAllowedRedirectToDifferentPort() throws IOException {
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/landing", ex -> respond(ex,
                ex.getRequestHeaders().containsKey("Authorization") ? 400 : 200,
                "text/plain", "landing", Map.of()));
        other.start();
        try {
            String destination = "http://127.0.0.1:" + other.getAddress().getPort() + "/landing";
            server.createContext("/jump-other-port", ex -> {
                if ("Bearer s3cret".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                    redirect(ex, destination);
                } else {
                    respond(ex, 401, "text/plain", "", Map.of());
                }
            });
            var item = plugin.collect(Map.of("seedUrls", base + "/jump-other-port",
                    "allowedHosts", "127.0.0.1", "token", "s3cret"), null, 10).items().getFirst();
            assertNull(item.preFailure());
            assertEquals(destination, item.sourceUrl());
        } finally {
            server.removeContext("/jump-other-port");
            other.stop(0);
        }
    }

    @Test
    void testConnectionAndPreview() {
        CollectionContracts.TestResult ok =
                plugin.testConnection(config(base + "/jump", "127.0.0.1"));
        assertTrue(ok.ok());
        assertTrue(ok.message().contains("HTTP 200"));

        CollectionContracts.TestResult fail =
                plugin.testConnection(Map.of("seedUrls", "ftp://x/y"));
        assertFalse(fail.ok());

        CollectionContracts.PreviewResult preview =
                plugin.preview(config(base + "/a\n" + base + "/b", ""), 1);
        assertEquals(1, preview.items().size());
        assertTrue(preview.limited());
    }

    private static Map<String, String> config(String seedUrls, String allowedHosts) {
        return Map.of("seedUrls", seedUrls, "allowedHosts", allowedHosts);
    }

    private static void redirect(HttpExchange ex, String location) throws IOException {
        ex.getResponseHeaders().set("Location", location);
        ex.sendResponseHeaders(302, -1);
        ex.close();
    }

    private static void respond(HttpExchange ex, int status, String contentType,
                                String body, Map<String, String> headers) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", contentType);
        headers.forEach((k, v) -> ex.getResponseHeaders().set(k, v));
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }
}
