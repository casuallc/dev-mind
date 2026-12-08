package com.devmind.knowledge.plugin;

import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateVersionRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-10 启动校验：已发布模板版本引用的分析插件版本必须仍已注册，
 * 缺失即启动失败——防止升级时静默移除已生效模板依赖的插件（同采集插件启动校验口径）。
 */
@Component
public class KnowledgeAnalysisPluginStartupCheck implements ApplicationRunner {

    private final KnowledgeAnalysisTemplateVersionRepository versions;
    private final KnowledgeAnalysisPluginRegistry registry;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisPluginStartupCheck(KnowledgeAnalysisTemplateVersionRepository versions,
                                               KnowledgeAnalysisPluginRegistry registry,
                                               ObjectMapper mapper) {
        this.versions = versions;
        this.registry = registry;
        this.mapper = mapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> missing = new ArrayList<>();
        for (KnowledgeAnalysisTemplateVersionEntity version : versions.findByStatus(
                KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED)) {
            for (Map<String, Object> step : readSteps(version)) {
                String pluginId = asString(step.get("pluginId"));
                String pluginVersion = asString(step.get("pluginVersion"));
                if (pluginId == null) {
                    continue;
                }
                if (pluginVersion == null || registry.find(pluginId, pluginVersion).isEmpty()) {
                    missing.add(version.getTemplateKey() + " v" + version.getVersion()
                            + " step=" + asString(step.get("stepKey"))
                            + "(" + pluginId + "@" + pluginVersion + ")");
                }
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("已发布的分析模板引用了未注册的分析插件版本，禁止启动: "
                    + String.join(", ", missing) + "；请恢复对应插件或发布新模板版本");
        }
    }

    private List<Map<String, Object>> readSteps(KnowledgeAnalysisTemplateVersionEntity version) {
        String json = version.getStepsJson();
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new IllegalStateException("分析模板步骤数据损坏: " + version.getId(), e);
        }
    }

    private static String asString(Object value) {
        return value == null ? null : value.toString();
    }
}
