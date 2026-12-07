package com.devmind.knowledge.plugin;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** FR-07 插件注册表：重复注册 fail-fast、按版本解析。 */
class KnowledgePluginRegistryTest {

    private static KnowledgeCollectionPlugin stub(String id, String version) {
        return new KnowledgeCollectionPlugin() {
            @Override
            public String pluginId() {
                return id;
            }

            @Override
            public String version() {
                return version;
            }

            @Override
            public CollectionContracts.TestResult testConnection(Map<String, String> config) {
                return CollectionContracts.TestResult.ok("ok");
            }

            @Override
            public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
                return new CollectionContracts.PreviewResult(List.of(), false, null);
            }

            @Override
            public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
                return new CollectionContracts.CollectResult(List.of(), false);
            }
        };
    }

    @Test
    void duplicatePluginIdAndVersionFailsFast() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> new KnowledgePluginRegistry(List.of(stub("a", "1"), stub("a", "1"))));
        assertTrue(e.getMessage().contains("a@1"));
    }

    @Test
    void findByExactVersionAndLatest() {
        KnowledgePluginRegistry registry = new KnowledgePluginRegistry(
                List.of(stub("a", "1"), stub("a", "2"), stub("b", "1")));
        assertTrue(registry.find("a", "1").isPresent());
        assertTrue(registry.find("a", "9").isEmpty());
        assertEquals("2", registry.findLatest("a").orElseThrow().version());
        assertEquals(2, registry.latestOfEach().size());
    }

    @Test
    void manualPluginRejectsCollect() {
        ManualCollectionPlugin manual = new ManualCollectionPlugin();
        assertEquals("manual", manual.pluginId());
        assertTrue(!manual.supportsCollect());
        assertThrows(Exception.class, () -> manual.collect(Map.of(), null, 10));
        assertTrue(manual.testConnection(Map.of()).ok());
    }
}
