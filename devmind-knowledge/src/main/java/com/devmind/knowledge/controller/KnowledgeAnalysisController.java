package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.PublishRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateCreateRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateVersionRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisPluginView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateVersionView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateView;
import com.devmind.knowledge.service.KnowledgeAnalysisTemplateService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-119 FR-10 分析插件目录与分析模板 REST。M2 仅提供模板创建/版本化/发布；
 * 试跑、停用、回退（M3）尚未开放。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeAnalysisController {

    private final KnowledgeAnalysisTemplateService templateService;
    private final IdentityService identityService;

    public KnowledgeAnalysisController(KnowledgeAnalysisTemplateService templateService,
                                       IdentityService identityService) {
        this.templateService = templateService;
        this.identityService = identityService;
    }

    // ---------------- 插件目录 ----------------

    @GetMapping("/analysis-plugins")
    public List<AnalysisPluginView> plugins() {
        return templateService.listPlugins();
    }

    // ---------------- 模板管理 ----------------

    @GetMapping("/analysis-templates")
    public List<AnalysisTemplateView> templates() {
        return templateService.listTemplates();
    }

    @PostMapping("/analysis-templates")
    public AnalysisTemplateDetailView create(@RequestBody TemplateCreateRequest req) {
        return templateService.create(req, identityService.currentActor());
    }

    @GetMapping("/analysis-templates/{id}")
    public AnalysisTemplateDetailView template(@PathVariable String id) {
        return templateService.getTemplate(id);
    }

    @GetMapping("/analysis-templates/{id}/versions")
    public List<AnalysisTemplateVersionView> versions(@PathVariable String id) {
        return templateService.listVersions(id);
    }

    @PostMapping("/analysis-templates/{id}/versions")
    public AnalysisTemplateVersionView createVersion(@PathVariable String id,
                                                     @RequestBody TemplateVersionRequest req) {
        return templateService.createVersion(id, req, identityService.currentActor());
    }

    @PostMapping("/analysis-template-versions/{id}/publish")
    public AnalysisTemplateVersionView publish(@PathVariable String id,
                                               @RequestBody(required = false) PublishRequest req) {
        return templateService.publish(id, req, identityService.currentActor());
    }
}
