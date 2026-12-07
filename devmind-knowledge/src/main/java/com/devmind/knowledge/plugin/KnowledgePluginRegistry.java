package com.devmind.knowledge.plugin;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CAP-119 FR-07 采集插件注册表：收集全部 {@link KnowledgeCollectionPlugin} bean，
 * {@code pluginId+version} 重复注册即启动失败（fail-fast，防实例引用歧义）。
 */
@Component
public class KnowledgePluginRegistry {

    private final Map<String, KnowledgeCollectionPlugin> byKey = new LinkedHashMap<>();

    public KnowledgePluginRegistry(List<KnowledgeCollectionPlugin> plugins) {
        for (KnowledgeCollectionPlugin plugin : plugins) {
            String key = key(plugin.pluginId(), plugin.version());
            KnowledgeCollectionPlugin clash = byKey.putIfAbsent(key, plugin);
            if (clash != null) {
                throw new IllegalStateException("采集插件重复注册 " + key + ": "
                        + clash.getClass().getName() + " 与 " + plugin.getClass().getName());
            }
        }
    }

    public Optional<KnowledgeCollectionPlugin> find(String pluginId, String version) {
        return Optional.ofNullable(byKey.get(key(pluginId, version)));
    }

    /** 按 ID 取已注册的最高版本（版本串按自然序比较，平台约定为递增数字串）。 */
    public Optional<KnowledgeCollectionPlugin> findLatest(String pluginId) {
        return byKey.values().stream()
                .filter(p -> p.pluginId().equals(pluginId))
                .max((a, b) -> compareVersion(a.version(), b.version()));
    }

    /** 每个插件 ID 的最新版本，供管理界面展示。 */
    public List<KnowledgeCollectionPlugin> latestOfEach() {
        Map<String, KnowledgeCollectionPlugin> latest = new LinkedHashMap<>();
        for (KnowledgeCollectionPlugin plugin : byKey.values()) {
            latest.merge(plugin.pluginId(), plugin,
                    (a, b) -> compareVersion(a.version(), b.version()) >= 0 ? a : b);
        }
        return new ArrayList<>(latest.values());
    }

    public static String key(String pluginId, String version) {
        return pluginId + "@" + version;
    }

    private static int compareVersion(String a, String b) {
        String[] pa = a.split("\\.");
        String[] pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parseInt(pa[i]) : 0;
            int vb = i < pb.length ? parseInt(pb[i]) : 0;
            if (va != vb) {
                return Integer.compare(va, vb);
            }
        }
        return a.compareTo(b);
    }

    private static int parseInt(String segment) {
        try {
            return Integer.parseInt(segment.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
