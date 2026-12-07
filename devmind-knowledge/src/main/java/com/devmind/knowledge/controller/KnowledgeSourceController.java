package com.devmind.knowledge.controller;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.CursorUpdateRequest;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.SourceUpsertRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ConfigFieldView;
import com.devmind.knowledge.dto.KnowledgeViews.PluginView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceInstanceView;
import com.devmind.knowledge.dto.KnowledgeViews.SourcePreviewView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceRunView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceTestView;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.plugin.KnowledgePluginRegistry;
import com.devmind.auth.IdentityService;
import com.devmind.knowledge.service.KnowledgeSourceService;
import com.devmind.knowledge.service.KnowledgeSourceSyncService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
    private final KnowledgeSourceService sourceService;
    private final KnowledgeSourceSyncService syncService;
    private final IdentityService identityService;

    public KnowledgeSourceController(KnowledgePluginRegistry registry,
                                     KnowledgeSourceService sourceService,
                                     KnowledgeSourceSyncService syncService,
                                     IdentityService identityService) {
        this.registry = registry;
        this.sourceService = sourceService;
        this.syncService = syncService;
        this.identityService = identityService;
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

    // ---------------- 来源实例管理 ----------------

    @GetMapping("/sources")
    public List<SourceInstanceView> sources() {
        return sourceService.list();
    }

    @PostMapping("/sources")
    public SourceInstanceView createSource(@RequestBody SourceUpsertRequest req) {
        return sourceService.create(req);
    }

    @GetMapping("/sources/{id}")
    public SourceInstanceView source(@PathVariable String id) {
        return sourceService.get(id);
    }

    @PutMapping("/sources/{id}")
    public SourceInstanceView updateSource(@PathVariable String id, @RequestBody SourceUpsertRequest req) {
        return sourceService.update(id, req);
    }

    @DeleteMapping("/sources/{id}")
    public void deleteSource(@PathVariable String id) {
        sourceService.delete(id);
    }

    @PostMapping("/sources/{id}/test")
    public SourceTestView testSource(@PathVariable String id) {
        return sourceService.test(id);
    }

    @PostMapping("/sources/{id}/preview")
    public SourcePreviewView previewSource(@PathVariable String id,
                                           @RequestParam(required = false) Integer limit) {
        return sourceService.preview(id, limit);
    }

    @PutMapping("/sources/{id}/cursor")
    public SourceInstanceView updateCursor(@PathVariable String id, @RequestBody CursorUpdateRequest req) {
        return sourceService.updateCursor(id, req);
    }

    // ---------------- 同步运行 ----------------

    @PostMapping("/sources/{id}/runs")
    public SourceRunView triggerRun(@PathVariable String id) {
        return syncService.triggerRun(id, identityService.currentActor());
    }

    @GetMapping("/sources/{id}/runs")
    public List<SourceRunView> runs(@PathVariable String id) {
        return syncService.listRuns(id);
    }

    @GetMapping("/sources/{id}/runs/{runId}")
    public SourceRunView run(@PathVariable String id, @PathVariable String runId) {
        return syncService.getRun(id, runId);
    }

    @PostMapping("/sources/{id}/runs/{runId}/retry")
    public SourceRunView retryRun(@PathVariable String id, @PathVariable String runId) {
        return syncService.retryRun(id, runId, identityService.currentActor());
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
