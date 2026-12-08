package com.devmind.knowledge.plugin;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CAP-119 FR-10 分析插件注册表：收集全部 {@link KnowledgeAnalysisPlugin} bean，
 * {@code pluginId+version} 重复注册即启动失败（fail-fast，防模板步骤引用歧义）。
 *
 * <p>与采集插件注册表不同，这里同时校验插件类型合法；列表按插件 ID + 自然版本升序返回，
 * 供管理界面把同一插件的多个版本分组展示。</p>
 */
@Component
public class KnowledgeAnalysisPluginRegistry {

    private final Map<String, KnowledgeAnalysisPlugin> byKey = new LinkedHashMap<>();

    public KnowledgeAnalysisPluginRegistry(List<KnowledgeAnalysisPlugin> plugins) {
        for (KnowledgeAnalysisPlugin plugin : plugins) {
            if (!AnalysisContracts.TYPE_STRUCTURED.equals(plugin.type())
                    && !AnalysisContracts.TYPE_AI.equals(plugin.type())) {
                throw new IllegalStateException("分析插件类型非法 " + key(plugin.pluginId(), plugin.version())
                        + ": " + plugin.type() + "（只允许 STRUCTURED/AI）");
            }
            String key = key(plugin.pluginId(), plugin.version());
            KnowledgeAnalysisPlugin clash = byKey.putIfAbsent(key, plugin);
            if (clash != null) {
                throw new IllegalStateException("分析插件重复注册 " + key + ": "
                        + clash.getClass().getName() + " 与 " + plugin.getClass().getName());
            }
        }
    }

    public Optional<KnowledgeAnalysisPlugin> find(String pluginId, String version) {
        return Optional.ofNullable(byKey.get(key(pluginId, version)));
    }

    /** 全部已注册插件，按 pluginId 升序、同 ID 内版本自然升序。 */
    public List<KnowledgeAnalysisPlugin> all() {
        List<KnowledgeAnalysisPlugin> plugins = new ArrayList<>(byKey.values());
        plugins.sort(Comparator.comparing(KnowledgeAnalysisPlugin::pluginId)
                .thenComparing(KnowledgeAnalysisPlugin::version, KnowledgeAnalysisPluginRegistry::compareVersion));
        return plugins;
    }

    /** 按 ID 取已注册的最高版本。 */
    public Optional<KnowledgeAnalysisPlugin> findLatest(String pluginId) {
        return byKey.values().stream()
                .filter(p -> p.pluginId().equals(pluginId))
                .max((a, b) -> compareVersion(a.version(), b.version()));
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
