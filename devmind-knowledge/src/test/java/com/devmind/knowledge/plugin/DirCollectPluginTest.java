package com.devmind.knowledge.plugin;

import com.devmind.common.exception.DevMindException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DirCollectPlugin：临时目录实测——排序相对路径游标、格式过滤、递归开关、
 * 原件内容、超限逐项预失败。
 */
class DirCollectPluginTest {

    @TempDir
    Path root;

    private final DirCollectPlugin plugin = new DirCollectPlugin();

    private Map<String, String> config(String extra) throws IOException {
        write(root.resolve("a.md"), "# 文档 A\n");
        write(root.resolve("b.txt"), "文本 B\n");
        Files.createDirectories(root.resolve("sub"));
        write(root.resolve("sub").resolve("c.md"), "# 文档 C\n");
        write(root.resolve("big.txt"), "x".repeat(1024 * 1024 + 64));
        write(root.resolve("ignored.bin"), new byte[]{0, 1, 2});
        write(root.resolve("legacy.doc"), "old".getBytes());
        return Map.of("rootDir", root.toString(), "maxFileSizeMb", "1", "extensions", extra);
    }

    @Test
    void collectScansSortedRelativePathsWithCursor() throws IOException {
        Map<String, String> config = config("");
        CollectionContracts.CollectResult result = plugin.collect(config, null, 10);
        assertEquals(4, result.items().size());
        assertEquals("a.md", result.items().get(0).sourceRecordId());
        assertEquals("b.txt", result.items().get(1).sourceRecordId());
        assertEquals("big.txt", result.items().get(2).sourceRecordId());
        assertEquals("sub/c.md", result.items().get(3).sourceRecordId());
        // big.txt 超限 → preFailure；其余携带字节与格式
        assertNotNull(result.items().get(2).preFailure());
        assertTrue(result.items().get(2).preFailure().contains("上限"));
        assertNull(result.items().get(0).preFailure());
        assertEquals("MD", result.items().get(0).format());
        assertEquals("# 文档 A\n", new String(result.items().get(0).fileBytes(),
                java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("sub/c.md", result.items().get(3).cursorAfter());
        assertFalse(result.hasMore());

        // 游标推进到 big.txt 之后只剩 sub/c.md（字典序跳过 ≤ 游标）
        CollectionContracts.CollectResult resumed =
                plugin.collect(config, "big.txt", 10);
        assertEquals(1, resumed.items().size());
        assertEquals("sub/c.md", resumed.items().get(0).sourceRecordId());
    }

    @Test
    void collectPagesByMaxItems() throws IOException {
        Map<String, String> config = config("");
        CollectionContracts.CollectResult first = plugin.collect(config, null, 2);
        assertEquals(2, first.items().size());
        assertTrue(first.hasMore());
        CollectionContracts.CollectResult second =
                plugin.collect(config, first.items().get(1).cursorAfter(), 2);
        assertEquals(2, second.items().size());
        assertFalse(second.hasMore());
    }

    @Test
    void rescanReadsChangedBytesEvenWhenSizeAndModificationTimeMatch() throws IOException {
        Map<String, String> config = config("");
        Path file = root.resolve("a.md");
        write(file, "# A\n");
        var modifiedAt = Files.getLastModifiedTime(file);
        var first = plugin.collect(config, null, 1).items().getFirst();
        write(file, "# B\n");
        Files.setLastModifiedTime(file, modifiedAt);
        var second = plugin.collect(config, null, 1).items().getFirst();
        assertTrue(plugin.rescanOnNewRun());
        assertNull(first.sourceRevision());
        assertNull(second.sourceRevision());
        assertEquals("# B\n", new String(second.fileBytes(), java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void extensionFilterAndRecursiveSwitch() throws IOException {
        Map<String, String> mdOnly = config("md");
        CollectionContracts.CollectResult md = plugin.collect(mdOnly, null, 10);
        assertEquals(2, md.items().size());
        assertEquals("a.md", md.items().get(0).sourceRecordId());
        assertEquals("sub/c.md", md.items().get(1).sourceRecordId());

        Map<String, String> flat = Map.of("rootDir", root.toString(),
                "recursive", "false", "maxFileSizeMb", "1");
        CollectionContracts.CollectResult nonRecursive = plugin.collect(flat, null, 10);
        assertEquals(3, nonRecursive.items().size());
        assertTrue(nonRecursive.items().stream()
                .noneMatch(i -> i.sourceRecordId().contains("/")));
    }

    @Test
    void testConnectionReportsAndValidatesRoot() throws IOException {
        CollectionContracts.TestResult ok = plugin.testConnection(config("md"));
        assertTrue(ok.ok());
        assertTrue(ok.message().contains("2 个文件"));

        CollectionContracts.TestResult fail =
                plugin.testConnection(Map.of("rootDir", root.resolve("missing").toString()));
        assertFalse(fail.ok());

        DevMindException e = assertThrows(DevMindException.class,
                () -> plugin.collect(Map.of("rootDir", ""), null, 10));
        assertEquals("BAD_REQUEST", e.getErrorCode().name());
    }

    @Test
    void previewListsFirstN() throws IOException {
        CollectionContracts.PreviewResult preview = plugin.preview(config(""), 2);
        assertEquals(2, preview.items().size());
        assertTrue(preview.limited());
        assertEquals("a.md", preview.items().get(0).sourceRecordId());
        assertNull(preview.items().get(0).sourceRevision());
    }

    private static void write(Path path, String text) throws IOException {
        Files.writeString(path, text, java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void write(Path path, byte[] bytes) throws IOException {
        Files.write(path, bytes);
    }
}
