package com.devmind.knowledge.plugin;

import com.devmind.common.exception.DevMindException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * E2eCollectPlugin：配置驱动条目、下标游标、失败模拟（单测直接实例化，不经 profile）。
 */
class E2eCollectPluginTest {

    private static final String ITEMS = """
            [
              {"recordId":"r1","revision":"1","title":"文档一","content":"内容一"},
              {"recordId":"r2","revision":"1","title":"文档二","content":"内容二"},
              {"recordId":"r3","revision":"1","title":"文档三","content":"内容三"}
            ]
            """;

    private final E2eCollectPlugin plugin = new E2eCollectPlugin(new ObjectMapper());

    @Test
    void collectPagesByIndexCursor() {
        CollectionContracts.CollectResult first = plugin.collect(Map.of("itemsJson", ITEMS), null, 2);
        assertEquals(2, first.items().size());
        assertTrue(first.hasMore());
        assertEquals("0", first.items().get(0).cursorAfter());
        assertEquals("1", first.items().get(1).cursorAfter());

        CollectionContracts.CollectResult second =
                plugin.collect(Map.of("itemsJson", ITEMS), first.items().get(1).cursorAfter(), 2);
        assertEquals(1, second.items().size());
        assertFalse(second.hasMore());
        assertEquals("r3", second.items().get(0).sourceRecordId());
        assertEquals("2", second.items().get(0).cursorAfter());
    }

    @Test
    void failRecordIdBlanksTitleToTriggerItemFailure() {
        CollectionContracts.CollectResult result =
                plugin.collect(Map.of("itemsJson", ITEMS, "failRecordId", "r2"), null, 10);
        assertEquals("文档一", result.items().get(0).title());
        assertTrue(result.items().get(1).title().isBlank());
        assertEquals("文档三", result.items().get(2).title());
    }

    @Test
    void failSwitchesSimulateConnectionAndCollectFailure() {
        assertFalse(plugin.testConnection(Map.of("itemsJson", ITEMS, "failConnect", "true")).ok());
        assertTrue(plugin.testConnection(Map.of("itemsJson", ITEMS)).ok());
        assertThrows(DevMindException.class,
                () -> plugin.collect(Map.of("itemsJson", ITEMS, "failCollect", "true"), null, 10));
    }

    @Test
    void previewMapsItems() {
        CollectionContracts.PreviewResult preview = plugin.preview(Map.of("itemsJson", ITEMS), 2);
        assertEquals(2, preview.items().size());
        assertEquals("r1", preview.items().get(0).sourceRecordId());
        assertEquals("文档一", preview.items().get(0).title());
    }

    @Test
    void expectTokenAssertsDecryptedSecretReachesPlugin() {
        Map<String, String> ok = Map.of("itemsJson", ITEMS, "token", "abc", "expectToken", "abc");
        assertTrue(plugin.testConnection(ok).ok());
        Map<String, String> bad = Map.of("itemsJson", ITEMS, "token", "xyz", "expectToken", "abc");
        assertFalse(plugin.testConnection(bad).ok());
        assertThrows(DevMindException.class, () -> plugin.collect(bad, null, 10));
    }
}
