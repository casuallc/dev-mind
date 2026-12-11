package com.devmind.knowledge.plugin;

import com.devmind.common.egress.EgressHostMatcher;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CAP-119 FR-20 链接采集插件（link/1）：抓取经授权的网页与内部 Wiki，
 * HTML 转 Markdown 后经统一接收网关登记为资料修订。
 *
 * <p>安全口径（FR-20「校验重定向与实际目标」）：</p>
 * <ul>
 *   <li>仅 http/https；重定向不自动跟随——每跳 Location 重新解析并复验 scheme 与
 *       allowedHosts，最多 5 跳；最终实际目标记入 sourceUrl，记录 ID 恒为种子链接；</li>
 *   <li>allowedHosts 逗号分隔主机规则（精确或 *.domain，与 CAP-70 EgressHostMatcher 同语义），
 *       空 = 不限主机（实例配置由管理员维护，即「经授权」）；凭据复用 FR-07 SECRET 受控配置
 *       （Bearer Token，由服务层加密落库、调用前解密）；</li>
 *   <li>单页正文体上限 2MB、内容类型仅接受 html/xhtml/plain/markdown——超限/不符条目以
 *       preFailure 记入运行明细（逐项失败可重试，不拖垮整轮运行）；</li>
 *   <li>游标 = 种子链接本身：追加链接场景下推进稳定；配置变更后经 KEEP/RESET 语义显式处理，
 *       兜底从头重放（幂等键防重复修订）。</li>
 * </ul>
 */
@Component
public class LinkFetchPlugin implements KnowledgeCollectionPlugin {

    static final String PLUGIN_ID = "link";
    static final String VERSION = "1";
    static final int MAX_REDIRECTS = 5;
    static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final String USER_AGENT = "DevMind-Knowledge/1.0";

    /** 钉死 HTTP/1.1（默认 h2c 升级头会丢请求体，见开发注意事项）；重定向手工处理。 */
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public String pluginId() {
        return PLUGIN_ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public boolean rescanOnNewRun() {
        return true;
    }

    @Override
    public List<CollectionContracts.ConfigField> configSchema() {
        return List.of(
                CollectionContracts.ConfigField.text("seedUrls", "链接清单（每行一个 URL）", true),
                CollectionContracts.ConfigField.string("allowedHosts",
                        "允许的主机（逗号分隔，空=不限；支持 *.domain 后缀通配）", false),
                CollectionContracts.ConfigField.secret("token", "访问凭据（Bearer Token，可空）", false),
                CollectionContracts.ConfigField.string("timeoutSeconds", "单页超时秒数（默认 30）", false),
                CollectionContracts.ConfigField.string("maxPages", "单次运行处理链接上限（默认 20）", false));
    }

    @Override
    public CollectionContracts.TestResult testConnection(Map<String, String> config) {
        List<String> seeds = seedUrls(config);
        if (seeds.isEmpty()) {
            return CollectionContracts.TestResult.fail("链接清单为空");
        }
        try {
            FetchResult result = fetch(seeds.get(0), hostRules(config), token(config), timeout(config));
            return CollectionContracts.TestResult.ok(
                    "首个链接可访问（HTTP " + result.status() + "），清单共 " + seeds.size() + " 条");
        } catch (RuntimeException e) {
            return CollectionContracts.TestResult.fail("首个链接访问失败: " + e.getMessage());
        }
    }

    @Override
    public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
        List<String> seeds = seedUrls(config);
        List<CollectionContracts.PreviewItem> items = seeds.stream()
                .limit(Math.max(limit, 1))
                .map(url -> new CollectionContracts.PreviewItem(url, null, url, "MD", null))
                .toList();
        return new CollectionContracts.PreviewResult(items, seeds.size() > items.size(),
                "共 " + seeds.size() + " 条链接（预览不实际抓取）");
    }

    @Override
    public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
        List<String> seeds = seedUrls(config);
        if (seeds.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "链接清单为空");
        }
        int from = 0;
        if (cursor != null && !cursor.isBlank()) {
            int idx = seeds.indexOf(cursor.trim());
            // 游标链接已从清单移除（配置变更）→ 从头重放，幂等键兜底不产生重复修订
            from = idx >= 0 ? idx + 1 : 0;
        }
        int pageCap = pagesCap(config);
        int size = Math.max(Math.min(maxItems <= 0 ? pageCap : maxItems, pageCap), 1);
        int end = Math.min(seeds.size(), from + size);
        List<String> rules = hostRules(config);
        String token = token(config);
        Duration timeout = timeout(config);
        List<CollectionContracts.CollectItem> batch = new ArrayList<>();
        for (int i = from; i < end; i++) {
            String url = seeds.get(i);
            try {
                FetchResult result = fetch(url, rules, token, timeout);
                batch.add(toItem(url, result));
            } catch (RuntimeException e) {
                batch.add(failedItem(url, clip(e.getMessage(), 480)));
            }
        }
        return new CollectionContracts.CollectResult(batch, end < seeds.size());
    }

    // ---------------- 抓取与重定向校验 ----------------

    private record FetchResult(URI finalUrl, int status, String contentType,
                               byte[] body, String etag, String lastModified) {
    }

    private static FetchResult fetch(String url, List<String> hostRules, String token,
                                     Duration timeout) {
        URI seed = validate(url, hostRules);
        URI current = seed;
        boolean sendToken = token != null && !token.isBlank();
        for (int hops = 0; hops <= MAX_REDIRECTS; hops++) {
            HttpRequest.Builder request = HttpRequest.newBuilder(current).GET()
                    .timeout(timeout)
                    .header("User-Agent", USER_AGENT);
            if (sendToken) {
                request.header("Authorization", "Bearer " + token);
            }
            HttpResponse<InputStream> response;
            try {
                response = CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DevMindException(ErrorCode.SERVICE_UNAVAILABLE, "链接访问被中断: " + url);
            } catch (IOException | IllegalArgumentException e) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "链接访问失败 " + abbrev(current) + ": " + e.getMessage());
            }
            int status = response.statusCode();
            if (status >= 300 && status < 400) {
                String location = response.headers().firstValue("Location").orElse(null);
                if (location == null || location.isBlank()) {
                    closeQuietly(response.body());
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "重定向缺少 Location 头: " + abbrev(current));
                }
                closeQuietly(response.body());
                current = validate(current.resolve(location.trim()), hostRules);
                sendToken = sendToken && sameOrigin(seed, current);
                continue;
            }
            if (status != 200) {
                closeQuietly(response.body());
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "链接返回 HTTP " + status + ": " + abbrev(current));
            }
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            String etag = stripQuotes(response.headers().firstValue("ETag").orElse(null));
            String lastModified = response.headers().firstValue("Last-Modified").orElse(null);
            byte[] body = readLimited(response.body());
            return new FetchResult(current, status, contentType, body, etag, lastModified);
        }
        throw new DevMindException(ErrorCode.BAD_REQUEST,
                "重定向超过 " + MAX_REDIRECTS + " 跳: " + url);
    }

    private static boolean sameOrigin(URI first, URI second) {
        return first.getScheme().equalsIgnoreCase(second.getScheme())
                && first.getHost().equalsIgnoreCase(second.getHost())
                && effectivePort(first) == effectivePort(second);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) {
            return uri.getPort();
        }
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    private static URI validate(String url, List<String> hostRules) {
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (URISyntaxException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "链接非法: " + url);
        }
        return validate(uri, hostRules);
    }

    /** 复验目标：仅 http/https 且主机在允许清单内（空清单 = 不限）。 */
    private static URI validate(URI uri, List<String> hostRules) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "仅支持 http/https 链接: " + abbrev(uri));
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "链接缺少主机名: " + abbrev(uri));
        }
        if (!hostRules.isEmpty()) {
            boolean allowed = hostRules.stream().anyMatch(rule -> EgressHostMatcher.matches(rule, host));
            if (!allowed) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "目标主机不在允许清单内: " + EgressHostMatcher.normalizeHost(host)
                                + "（" + abbrev(uri) + "）");
            }
        }
        return uri;
    }

    private static byte[] readLimited(InputStream body) {
        try (InputStream in = body) {
            byte[] buf = new byte[8192];
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(65536);
            int total = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "页面正文超过 " + (MAX_BODY_BYTES / 1024 / 1024) + "MB 上限");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "读取页面正文失败: " + e.getMessage());
        }
    }

    private static void closeQuietly(InputStream body) {
        if (body == null) {
            return;
        }
        try {
            body.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------- 条目转换 ----------------

    private static CollectionContracts.CollectItem toItem(String seedUrl, FetchResult result) {
        String contentType = result.contentType() == null
                ? "" : result.contentType().toLowerCase(Locale.ROOT);
        boolean html = contentType.contains("text/html") || contentType.contains("application/xhtml");
        boolean plain = contentType.isBlank() || contentType.contains("text/plain")
                || contentType.contains("text/markdown");
        if (!html && !plain) {
            return failedItem(seedUrl, "不支持的内容类型: " + result.contentType());
        }
        Charset charset = charsetOf(contentType);
        String text = new String(result.body(), charset);
        String markdown = html ? HtmlToMarkdown.convert(text) : text.strip();
        if (markdown.isBlank()) {
            return failedItem(seedUrl, "页面无可提取正文");
        }
        String title = html ? HtmlToMarkdown.extractTitle(text) : null;
        if (title == null || title.isBlank()) {
            title = seedUrl;
        }
        // 只有强 ETag 作为源修订号；Last-Modified 仅作为更新时间。
        String revision = result.etag() != null && !result.etag().isBlank()
                ? result.etag() : null;
        Instant updatedAt = parseHttpDate(result.lastModified());
        return new CollectionContracts.CollectItem(seedUrl, revision, clip(title, 480), "MD",
                markdown, null, null, null,
                result.finalUrl().toString(), seedUrl, updatedAt,
                List.of(), List.of(), List.of(), null, seedUrl, null);
    }

    private static CollectionContracts.CollectItem failedItem(String seedUrl, String reason) {
        return new CollectionContracts.CollectItem(seedUrl, null, seedUrl, "MD",
                null, null, null, null, null, null, null,
                List.of(), List.of(), List.of(), null, seedUrl, reason);
    }

    // ---------------- 配置解析 ----------------

    static List<String> seedUrls(Map<String, String> config) {
        String raw = config.getOrDefault("seedUrls", "");
        Set<String> urls = new LinkedHashSet<>();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty()) {
                urls.add(trimmed);
            }
        }
        return List.copyOf(urls);
    }

    static List<String> hostRules(Map<String, String> config) {
        String raw = config.getOrDefault("allowedHosts", "");
        List<String> rules = new ArrayList<>();
        for (String part : raw.split(",")) {
            String normalized = EgressHostMatcher.normalizePattern(part);
            if (!normalized.isEmpty()) {
                rules.add(normalized);
            }
        }
        return rules;
    }

    private static String token(Map<String, String> config) {
        String token = config.getOrDefault("token", "");
        return token.isBlank() ? null : token.trim();
    }

    private static Duration timeout(Map<String, String> config) {
        int seconds = parseInt(config.get("timeoutSeconds"), 30);
        seconds = Math.max(5, Math.min(seconds, 120));
        return Duration.ofSeconds(seconds);
    }

    private static int pagesCap(Map<String, String> config) {
        return Math.max(1, Math.min(parseInt(config.get("maxPages"), 20), 500));
    }

    private static int parseInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    // ---------------- 小工具 ----------------

    private static Charset charsetOf(String contentType) {
        int idx = contentType.indexOf("charset=");
        if (idx >= 0) {
            String name = contentType.substring(idx + 8).replaceAll("[;\\s].*$", "").trim();
            try {
                return Charset.forName(name);
            } catch (RuntimeException ignored) {
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Instant parseHttpDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String stripQuotes(String etag) {
        if (etag == null) {
            return null;
        }
        String v = etag.trim();
        if (v.startsWith("W/")) {
            return null;
        }
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
        }
        return v;
    }

    private static String abbrev(URI uri) {
        String s = uri.toString();
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
