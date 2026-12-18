package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.PublishRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.RollbackRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateCreateRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateTrialRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateVersionRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisPluginView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateVersionView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTrialView;
import com.devmind.knowledge.service.KnowledgeAnalysisRunService;
import com.devmind.knowledge.service.KnowledgeAnalysisTemplateService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-119 FR-10 分析插件目录与分析模板 REST。M2 提供模板创建/版本化/发布；
 * FR-16 补齐试跑、停用、回退与版本删除（版本不可变，回退生成新的发布版本）。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeAnalysisController {

    private final KnowledgeAnalysisTemplateService templateService;
    private final KnowledgeAnalysisRunService analysisRuns;
    private final IdentityService identityService;

    public KnowledgeAnalysisController(KnowledgeAnalysisTemplateService templateService,
                                       KnowledgeAnalysisRunService analysisRuns,
                                       IdentityService identityService) {
        this.templateService = templateService;
        this.analysisRuns = analysisRuns;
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

    // ---------------- FR-16 治理 ----------------

    /** 试跑：任意状态版本（含草稿）用可读样本修订同步执行，返回产物与相对现版本的差异。 */
    @PostMapping("/analysis-template-versions/{id}/trial")
    public AnalysisTrialView trial(@PathVariable String id,
                                   @RequestBody(required = false) TemplateTrialRequest req) {
        return analysisRuns.trial(id, req == null ? null : req.revisionIds());
    }

    /** 停用已发布版本；同模板推荐/选链自动回落到更低版本的已发布版本。 */
    @PostMapping("/analysis-template-versions/{id}/disable")
    public AnalysisTemplateVersionView disable(@PathVariable String id) {
        return templateService.disable(id, identityService.currentActor());
    }

    /** 回退：以历史版本内容生成新的已发布版本，历史版本保持不变。 */
    @PostMapping("/analysis-template-versions/{id}/rollback")
    public AnalysisTemplateVersionView rollback(@PathVariable String id,
                                                @RequestBody(required = false) RollbackRequest req) {
        return templateService.rollback(id, req, identityService.currentActor());
    }

    /** 删除草稿/已停用版本；已发布或被排队/执行中任务引用的版本拒绝删除。 */
    @DeleteMapping("/analysis-template-versions/{id}")
    public void deleteVersion(@PathVariable String id) {
        templateService.deleteVersion(id);
    }

    /** FR-24 删除整个模板：仍有已发布版本或被排队/执行中任务引用时拒绝，否则级联删除全部版本。 */
    @DeleteMapping("/analysis-templates/{id}")
    public void deleteTemplate(@PathVariable String id) {
        templateService.deleteTemplate(id);
    }
}
