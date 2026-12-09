package com.devmind.knowledge.plugin;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.service.KnowledgeFileSupport;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * CAP-119 FR-20 目录采集插件（dir/1）：按配置目录自动采集文档文件，
 * 经统一接收网关登记为资料修订；适用于共享文档库/导出目录等「目录或订阅」来源。
 *
 * <p>安全与一致性口径：</p>
 * <ul>
 *   <li>rootDir 归一化后扫描；不跟随符号链接（跳过），防越出根目录；</li>
 *   <li>扩展名白名单默认与 FR-02 一致（pdf/docx/pptx/xlsx/md/txt），可按配置收窄；
 *       旧格式 doc/ppt/xls 与未知后缀不入清单（网关同样会拒绝）；</li>
 *   <li>条目以「相对路径的 posix 字符串」为 recordId 与游标：按字典序稳定排序，
 *       游标推进到最后连续确认条目；新增文件若排到游标之前会被略过（目录预期追加为主，
 *       见 CAP-119 风险节），重放经幂等键兜底不产生重复修订；</li>
 *   <li>源修订号 = 相对路径+大小+mtime 的摘要：重命名/移动视为新记录，原地修改生成新修订；</li>
 *   <li>单文件超过 maxFileSizeMb（默认 20MB）记 preFailure 逐项失败，不拖垮整轮运行。</li>
 * </ul>
 */
@Component
public class DirCollectPlugin implements KnowledgeCollectionPlugin {

    static final String PLUGIN_ID = "dir";
    static final String VERSION = "1";
    private static final int TEST_SCAN_CAP = 1000;
    private static final int MAX_SCAN_ENTRIES = 100_000;

    @Override
    public String pluginId() {
        return PLUGIN_ID;
    }

    @Override
    public String version() {
        return VERSION;
    }

    @Override
    public List<CollectionContracts.ConfigField> configSchema() {
        return List.of(
                CollectionContracts.ConfigField.string("rootDir", "采集根目录（绝对路径）", true),
                CollectionContracts.ConfigField.string("extensions",
                        "扩展名白名单（逗号分隔，空=全部支持格式 pdf/docx/pptx/xlsx/md/txt）", false),
                new CollectionContracts.ConfigField("recursive", "递归子目录", "BOOLEAN",
                        false, "true", null, List.of()),
                new CollectionContracts.ConfigField("maxFileSizeMb", "单文件上限 MB",
                        "NUMBER", false, "20", null, List.of()));
    }

    @Override
    public CollectionContracts.TestResult testConnection(Map<String, String> config) {
        Path root;
        boolean recursive;
        Set<String> extensions;
        try {
            root = resolveRoot(config);
            recursive = recursive(config);
            extensions = extensions(config);
        } catch (RuntimeException e) {
            return CollectionContracts.TestResult.fail(e.getMessage());
        }
        int count = 0;
        try (Stream<Path> stream = walk(root, recursive)) {
            for (Path ignored : (Iterable<Path>) stream
                    .filter(Files::isRegularFile).filter(p -> !Files.isSymbolicLink(p))
                    .filter(p -> extensions.contains(KnowledgeFileSupport.extensionOf(
                            p.getFileName().toString())))
                    .limit(TEST_SCAN_CAP)::iterator) {
                count++;
            }
        } catch (IOException e) {
            return CollectionContracts.TestResult.fail("目录读取失败: " + e.getMessage());
        }
        String suffix = count >= TEST_SCAN_CAP ? "（已截断统计至 " + TEST_SCAN_CAP + "）" : "";
        return CollectionContracts.TestResult.ok(
                "目录可访问，匹配 " + count + " 个文件" + suffix + "（递归=" + recursive + "）");
    }

    @Override
    public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
        List<Entry> entries = scan(config);
        List<CollectionContracts.PreviewItem> items = entries.stream()
                .limit(Math.max(limit, 1))
                .map(e -> new CollectionContracts.PreviewItem(e.relativePath(),
                        revisionOf(e), e.fileName(), e.format(), e.modifiedAt()))
                .toList();
        return new CollectionContracts.PreviewResult(items, entries.size() > items.size(),
                "共 " + entries.size() + " 个匹配文件");
    }

    @Override
    public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
        List<Entry> entries = scan(config);
        String mark = cursor == null || cursor.isBlank() ? null : cursor.trim();
        int size = Math.max(maxItems, 1);
        long limitBytes = maxFileSizeMb(config) * 1024L * 1024L;
        List<CollectionContracts.CollectItem> batch = new ArrayList<>();
        boolean hasMore = false;
        for (Entry entry : entries) {
            if (mark != null && entry.relativePath().compareTo(mark) <= 0) {
                continue;
            }
            if (batch.size() >= size) {
                hasMore = true;
                break;
            }
            batch.add(toItem(entry, limitBytes));
        }
        return new CollectionContracts.CollectResult(batch, hasMore);
    }

    // ---------------- 扫描 ----------------

    private record Entry(Path path, String relativePath, String fileName, String format,
                         long bytes, Instant modifiedAt) {
    }

    /** 全量排序扫描（含格式过滤）；目录规模超 MAX_SCAN_ENTRIES 直接报错防失控。 */
    private static List<Entry> scan(Map<String, String> config) {
        Path root = resolveRoot(config);
        boolean recursive = recursive(config);
        Set<String> extensions = extensions(config);
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> stream = walk(root, recursive)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (!Files.isRegularFile(path) || Files.isSymbolicLink(path)) {
                    continue;
                }
                String fileName = path.getFileName().toString();
                String ext = KnowledgeFileSupport.extensionOf(fileName);
                if (!extensions.contains(ext)) {
                    continue;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(path, BasicFileAttributes.class);
                } catch (IOException e) {
                    continue;
                }
                String relative = root.relativize(path).toString().replace('\\', '/');
                entries.add(new Entry(path, relative, fileName,
                        ext.toUpperCase(Locale.ROOT), attrs.size(),
                        attrs.lastModifiedTime().toInstant()));
                if (entries.size() > MAX_SCAN_ENTRIES) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "目录匹配文件超过 " + MAX_SCAN_ENTRIES + "，请收窄扩展名或拆分来源实例");
                }
            }
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "目录读取失败: " + e.getMessage());
        }
        entries.sort((a, b) -> a.relativePath().compareTo(b.relativePath()));
        return entries;
    }

    private static Stream<Path> walk(Path root, boolean recursive) throws IOException {
        return Files.walk(root, recursive ? Integer.MAX_VALUE : 1);
    }

    // ---------------- 条目转换 ----------------

    private static CollectionContracts.CollectItem toItem(Entry entry, long limitBytes) {
        String revision = revisionOf(entry);
        if (entry.bytes() > limitBytes) {
            return failedItem(entry, revision,
                    "文件超过单文件上限（" + entry.bytes() / 1024 / 1024 + "MB）");
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(entry.path());
        } catch (IOException e) {
            return failedItem(entry, revision, "文件读取失败: " + clip(e.getMessage(), 400));
        }
        return new CollectionContracts.CollectItem(entry.relativePath(), revision,
                clip(entry.fileName(), 480), entry.format(), null, bytes,
                entry.fileName(), null, null, entry.relativePath(), entry.modifiedAt(),
                List.of(), List.of(), List.of(), null, entry.relativePath(), null);
    }

    private static CollectionContracts.CollectItem failedItem(Entry entry, String revision,
                                                              String reason) {
        return new CollectionContracts.CollectItem(entry.relativePath(), revision,
                entry.fileName(), entry.format(), null, null, null, null,
                null, entry.relativePath(), entry.modifiedAt(),
                List.of(), List.of(), List.of(), null, entry.relativePath(), reason);
    }

    /** 源修订号：路径+大小+mtime 摘要前 12 位（原地修改 → 新修订；重命名/移动 → 新记录）。 */
    private static String revisionOf(Entry entry) {
        String basis = entry.relativePath() + ":" + entry.bytes() + ":"
                + entry.modifiedAt().toEpochMilli();
        String hex = sha256(basis.getBytes(StandardCharsets.UTF_8));
        return "d" + hex.substring(0, 12);
    }

    // ---------------- 配置解析 ----------------

    private static Path resolveRoot(Map<String, String> config) {
        String raw = config.getOrDefault("rootDir", "").trim();
        if (raw.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "rootDir 未配置");
        }
        Path root = Paths.get(raw).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "采集根目录不存在或不是目录: " + raw);
        }
        return root;
    }

    private static boolean recursive(Map<String, String> config) {
        String raw = config.getOrDefault("recursive", "true").trim();
        return !raw.equalsIgnoreCase("false");
    }

    private static Set<String> extensions(Map<String, String> config) {
        String raw = config.getOrDefault("extensions", "").trim();
        if (raw.isEmpty()) {
            return KnowledgeFileSupport.SUPPORTED;
        }
        Set<String> set = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String ext = part.trim().toLowerCase(Locale.ROOT);
            if (!ext.isEmpty()) {
                set.add(ext);
            }
        }
        if (set.isEmpty()) {
            return KnowledgeFileSupport.SUPPORTED;
        }
        return set;
    }

    private static long maxFileSizeMb(Map<String, String> config) {
        String raw = config.getOrDefault("maxFileSizeMb", "20").trim();
        try {
            long value = Long.parseLong(raw);
            return Math.max(1, Math.min(value, 100));
        } catch (NumberFormatException e) {
            return 20;
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(bytes);
            StringBuilder out = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                out.append(Character.forDigit((b >> 4) & 0xF, 16));
                out.append(Character.forDigit(b & 0xF, 16));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String clip(String text, int max) {
        if (text == null) {
            return null;
        }
        return text.length() <= max ? text : text.substring(0, max);
    }
}
