package com.devmind.knowledge.plugin;

import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * CAP-119 FR-07/O6 启动校验：被「启用」来源实例引用的插件版本必须已注册，
 * 缺失即启动失败——防止升级时静默移除仍被引用的插件版本。
 */
@Component
public class KnowledgePluginStartupCheck implements ApplicationRunner {

    private final KnowledgeSourceInstanceRepository sources;
    private final KnowledgePluginRegistry registry;

    public KnowledgePluginStartupCheck(KnowledgeSourceInstanceRepository sources,
                                       KnowledgePluginRegistry registry) {
        this.sources = sources;
        this.registry = registry;
    }

    @Override
    public void run(ApplicationArguments args) {
        List<String> missing = new ArrayList<>();
        for (KnowledgeSourceInstanceEntity instance : sources.findAll()) {
            if (!KnowledgeSourceInstanceEntity.STATUS_ACTIVE.equals(instance.getStatus())) {
                continue;
            }
            if (registry.find(instance.getPluginId(), instance.getPluginVersion()).isEmpty()) {
                missing.add(instance.getId() + "(" + instance.getPluginId() + "@"
                        + instance.getPluginVersion() + ")");
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException(
                    "启用中的知识来源实例引用了未注册的采集插件版本，禁止启动: " + String.join(", ", missing)
                            + "；请先停用实例或恢复对应插件版本");
        }
    }
}
