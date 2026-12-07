package com.devmind.knowledge.controller;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeViews.ConfigFieldView;
import com.devmind.knowledge.dto.KnowledgeViews.PluginView;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.plugin.KnowledgePluginRegistry;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-119 FR-07 采集插件与来源实例 REST。本控制器只做绑定与视图装配，
 * 实例管理/同步运行逻辑在 KnowledgeSourceService / KnowledgeSourceSyncService。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeSourceController {

    private final KnowledgePluginRegistry registry;

    public KnowledgeSourceController(KnowledgePluginRegistry registry) {
        this.registry = registry;
    }

    // ---------------- 插件目录 ----------------

    @GetMapping("/plugins")
    public List<PluginView> plugins() {
        return registry.latestOfEach().stream().map(KnowledgeSourceController::toView).toList();
    }

    @GetMapping("/plugins/{pluginId}/config-schema")
    public PluginView configSchema(@PathVariable String pluginId) {
        KnowledgeCollectionPlugin plugin = registry.findLatest(pluginId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "采集插件不存在: " + pluginId));
        return toView(plugin);
    }

    static PluginView toView(KnowledgeCollectionPlugin plugin) {
        List<ConfigFieldView> schema = plugin.configSchema().stream()
                .map(KnowledgeSourceController::toView)
                .toList();
        return new PluginView(plugin.pluginId(), plugin.version(), plugin.supportsCollect(), schema);
    }

    private static ConfigFieldView toView(CollectionContracts.ConfigField field) {
        return new ConfigFieldView(field.key(), field.label(), field.type(), field.required(),
                field.defaultValue(), field.placeholder(), field.options());
    }
}
