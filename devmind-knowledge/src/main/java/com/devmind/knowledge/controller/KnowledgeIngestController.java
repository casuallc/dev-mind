package com.devmind.knowledge.controller;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.IngestCommand;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.AnalysisBatchCreateRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.AnalysisBatchRetryRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.AnalysisRunRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.FlowBackRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.MultiMaterialRunRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisBatchDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisBatchSummaryView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRecommendationView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisResultView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisRunView;
import com.devmind.knowledge.dto.KnowledgeViews.AnomalyView;
import com.devmind.knowledge.dto.KnowledgeViews.ArtifactView;
import com.devmind.knowledge.dto.KnowledgeViews.ClassificationsView;
import com.devmind.knowledge.dto.KnowledgeViews.GrantView;
import com.devmind.knowledge.dto.KnowledgeViews.ItemRevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.MaterialDetailView;
import com.devmind.knowledge.dto.KnowledgeViews.MaterialView;
import com.devmind.knowledge.dto.KnowledgeViews.OutlineView;
import com.devmind.knowledge.dto.KnowledgeViews.ParseRunView;
import com.devmind.knowledge.dto.KnowledgeViews.ReceiptView;
import com.devmind.knowledge.dto.KnowledgeViews.RevisionView;
import com.devmind.knowledge.dto.KnowledgeViews.SearchFilters;
import com.devmind.knowledge.dto.KnowledgeViews.SearchResultView;
import com.devmind.knowledge.dto.KnowledgeViews.SectionView;
import com.devmind.knowledge.dto.KnowledgeViews.SubmissionView;
import com.devmind.knowledge.dto.SubmitRequest;
import com.devmind.knowledge.service.KnowledgeAccessGateway;
import com.devmind.knowledge.service.KnowledgeAnalysisBatchService;
import com.devmind.knowledge.service.KnowledgeAnalysisFlowBackService;
import com.devmind.knowledge.service.KnowledgeAnalysisRunService;
import com.devmind.knowledge.service.KnowledgeIngestService;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * CAP-119 M0 REST API：统一接收（JSON/文件）+ 资料读取/检索/授权/异常。
 * 权限判定全在服务层；本控制器只做绑定、格式归一与响应封装。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeIngestController {

    private final KnowledgeIngestService ingest;
    private final KnowledgeAccessGateway gateway;
    private final KnowledgeAnalysisRunService analysisRuns;
    private final KnowledgeAnalysisBatchService analysisBatches;
    private final KnowledgeAnalysisFlowBackService flowBack;
    private final KnowledgeProperties props;

    public KnowledgeIngestController(KnowledgeIngestService ingest,
                                     KnowledgeAccessGateway gateway,
                                     KnowledgeAnalysisRunService analysisRuns,
                                     KnowledgeAnalysisBatchService analysisBatches,
                                     KnowledgeAnalysisFlowBackService flowBack,
                                     KnowledgeProperties props) {
        this.ingest = ingest;
        this.gateway = gateway;
        this.analysisRuns = analysisRuns;
        this.analysisBatches = analysisBatches;
        this.flowBack = flowBack;
        this.props = props;
    }

    // ---------------- 字典与接收 ----------------

    @GetMapping("/classifications")
    public ClassificationsView classifications() {
        return gateway.classifications();
    }

    /** FR-11 录入选链推荐：内容类型命中优先、业务领域其次；未声明类型的通用模板兜底。 */
    @GetMapping("/analysis-recommendations")
    public List<AnalysisRecommendationView> analysisRecommendations(
            @RequestParam(required = false) String businessDomains,
            @RequestParam(required = false) String contentTypes) {
        return analysisRuns.recommend(split(businessDomains), split(contentTypes));
    }

    @PostMapping("/submissions")
    public ReceiptView submitJson(@RequestBody SubmitRequest req) {
        return ingest.submit(toCommand(req));
    }

    /** 文件提交：multipart 字段与 JSON 对齐，分类用逗号分隔。 */
    @PostMapping(value = "/submissions/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ReceiptView submitFile(@RequestPart("file") MultipartFile file,
                                  @RequestParam String protocolVersion,
                                  @RequestParam String submissionKey,
                                  @RequestParam String title,
                                  @RequestParam(required = false) String sourceType,
                                  @RequestParam(required = false) String sourceInstanceId,
                                  @RequestParam(required = false) String sourceRecordId,
                                  @RequestParam(required = false) String sourceRevision,
                                  @RequestParam(required = false) String sourceUrl,
                                  @RequestParam(required = false) String sourceLocation,
                                  @RequestParam(required = false) String sourceUpdatedAt,
                                  @RequestParam(required = false) String collectedAt,
                                  @RequestParam(required = false) String businessDomains,
                                  @RequestParam(required = false) String contentTypes,
                                  @RequestParam(required = false) String valueSource,
                                  @RequestParam(required = false) String tags,
                                  @RequestParam(required = false) String accessMode,
                                  @RequestParam(required = false) String sensitivity,
                                  @RequestParam(required = false) String projectId,
                                  @RequestParam(required = false) String maintainer,
                                  @RequestParam(required = false) String analysisTemplateVersionId) {
        long maxBytes = (long) props.getMaxContentMb() * 1024 * 1024;
        if (file.getSize() > maxBytes) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "文件超过上限 " + props.getMaxContentMb() + "MB");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "文件读取失败: " + e.getMessage());
        }
        return ingest.submit(new IngestCommand(protocolVersion, sourceType, sourceInstanceId,
                submissionKey, sourceRecordId, sourceRevision, title, null, null, bytes,
                file.getOriginalFilename(), file.getContentType(), sourceUrl, sourceLocation,
                sourceUpdatedAt, collectedAt, split(businessDomains), split(contentTypes),
                valueSource, split(tags), accessMode, sensitivity, projectId, null, maintainer,
                analysisTemplateVersionId));
    }

    @GetMapping("/submissions")
    public List<SubmissionView> submissions(@RequestParam(required = false) String status) {
        return gateway.submissions(status);
    }

    @GetMapping("/submissions/{id}")
    public SubmissionView submission(@PathVariable String id) {
        return gateway.submission(id);
    }

    // ---------------- 资料 / 修订 ----------------

    @GetMapping("/materials")
    public List<MaterialView> materials(@RequestParam(required = false) String status,
                                        @RequestParam(required = false) Integer size) {
        return gateway.materials(status, size);
    }

    @GetMapping("/materials/{id}")
    public MaterialDetailView material(@PathVariable String id) {
        return gateway.material(id);
    }

    /** 资料删除：管理方（ADMIN/维护人/MANAGE 授权）可删，排队/执行中分析任务未结束时 409。 */
    @DeleteMapping("/materials/{id}")
    public void deleteMaterial(@PathVariable String id) {
        ingest.deleteMaterial(id);
    }

    @GetMapping("/material-revisions/{id}")
    public RevisionView revision(@PathVariable String id) {
        return gateway.revision(id);
    }

    @GetMapping("/material-revisions/{id}/original")
    public ResponseEntity<byte[]> original(@PathVariable String id) {
        KnowledgeAccessGateway.OriginalFile file = gateway.original(id);
        String type = file.contentType() == null || file.contentType().isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE : file.contentType();
        ContentDisposition disposition = ContentDisposition.attachment()
                .filename(file.originalName() == null ? id : file.originalName(), StandardCharsets.UTF_8)
                .build();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                .contentType(MediaType.parseMediaType(type))
                .body(file.bytes());
    }

    @GetMapping("/material-revisions/{id}/artifacts")
    public List<ArtifactView> artifacts(@PathVariable String id) {
        return gateway.artifactList(id);
    }

    @GetMapping("/material-revisions/{id}/outline")
    public OutlineView outline(@PathVariable String id) {
        return gateway.outline(id);
    }

    @GetMapping("/material-revisions/{id}/sections/{sectionRef}")
    public SectionView section(@PathVariable String id, @PathVariable String sectionRef,
                               @RequestParam(required = false) Integer offset,
                               @RequestParam(required = false) Integer limit) {
        return gateway.section(id, sectionRef, offset, limit);
    }

    @PostMapping("/material-revisions/{id}/parse-runs")
    public ParseRunView retryParse(@PathVariable String id) {
        return gateway.retryParse(id);
    }

    /** FR-11 重新选链：同一修订新建分析任务，历史任务与结果保留。 */
    @PostMapping("/material-revisions/{id}/analysis-runs")
    public AnalysisRunView reselectAnalysis(@PathVariable String id,
                                            @RequestBody AnalysisRunRequest req) {
        return analysisRuns.reselect(id, req == null ? null : req.templateVersionId());
    }

    @GetMapping("/material-revisions/{id}/analysis-runs")
    public List<AnalysisRunView> analysisRuns(@PathVariable String id) {
        return analysisRuns.runs(id);
    }

    @GetMapping("/analysis-runs/{id}")
    public AnalysisRunView analysisRun(@PathVariable String id) {
        return analysisRuns.run(id);
    }

    /** FR-14 多资料分析：revisionIds 首项为主资料，全部需当前用户可读。 */
    @PostMapping("/analysis-runs")
    public AnalysisRunView createMultiMaterialAnalysis(@RequestBody MultiMaterialRunRequest req) {
        return analysisRuns.createMultiMaterialRun(req == null ? null : req.revisionIds(),
                req == null ? null : req.templateVersionId());
    }

    /** FR-14 分析结果聚合：摘要/分类建议/候选知识/差异/冲突/证据缺口/待核实项。 */
    @GetMapping("/analysis-runs/{id}/result")
    public AnalysisResultView analysisResult(@PathVariable String id) {
        return analysisRuns.result(id);
    }

    /** FR-15 分析成果回流：选中候选生成新草稿，保留上游任务/证据/授权输入清单。 */
    @PostMapping("/analysis-runs/{id}/drafts")
    public List<ItemRevisionView> flowBackDrafts(@PathVariable String id,
                                                 @RequestBody(required = false) FlowBackRequest req) {
        return flowBack.flowBack(id, req == null ? null : req.candidateIndexes());
    }

    /** FR-12 失败重试：复用成功步骤，从未完成步骤继续执行。 */
    @PostMapping("/analysis-runs/{id}/retry")
    public AnalysisRunView retryAnalysisRun(@PathVariable String id) {
        return analysisRuns.retry(id);
    }

    /** FR-23 删除分析运行：终态且未被回流草稿/批次台账/当前选链引用，创建人或 manage-analysis 管理员可删。 */
    @DeleteMapping("/analysis-runs/{id}")
    public void deleteAnalysisRun(@PathVariable String id) {
        analysisRuns.deleteRun(id);
    }

    // ---------------- FR-19 批量分析 ----------------

    /** 发起批量分析：逐项记录读取/成功/失败/跳过，部分失败以 PARTIAL 返回。 */
    @PostMapping("/analysis-batches")
    public AnalysisBatchDetailView createAnalysisBatch(
            @RequestBody AnalysisBatchCreateRequest req) {
        if (req == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "批量分析请求不能为空");
        }
        return analysisBatches.create(req.templateVersionId(), req.revisionIds(),
                req.materialIds(), req.name(), req.concurrency());
    }

    /** 批次列表：只返回当前用户可见批次（管理员可见全部）。 */
    @GetMapping("/analysis-batches")
    public List<AnalysisBatchSummaryView> analysisBatches() {
        return analysisBatches.list();
    }

    /** 批次明细：汇总计数 + 逐项清单（失败/跳过原因、运行状态、可重试状态）。 */
    @GetMapping("/analysis-batches/{id}")
    public AnalysisBatchDetailView analysisBatch(@PathVariable String id) {
        return analysisBatches.detail(id);
    }

    /** 失败/跳过条目重试：可指定 itemIds 单独重试，空则全部可重试条目。 */
    @PostMapping("/analysis-batches/{id}/retry")
    public AnalysisBatchDetailView retryAnalysisBatch(
            @PathVariable String id,
            @RequestBody(required = false) AnalysisBatchRetryRequest req) {
        return analysisBatches.retry(id, req == null ? null : req.itemIds());
    }

    // ---------------- 检索 / 异常 / 授权 ----------------

    /** FR-21 组合检索：keyword 与各筛选均为可选且 AND 组合，全部为空返回 400。 */
    @GetMapping("/search")
    public SearchResultView search(@RequestParam(required = false) String keyword,
                                   @RequestParam(required = false) Integer size,
                                   @RequestParam(required = false) String kind,
                                   @RequestParam(required = false) String domain,
                                   @RequestParam(required = false) String contentType,
                                   @RequestParam(required = false) String product,
                                   @RequestParam(required = false) String version,
                                   @RequestParam(required = false) String env,
                                   @RequestParam(required = false) String sourceId,
                                   @RequestParam(required = false) String status) {
        return gateway.search(keyword, size,
                new SearchFilters(kind, domain, contentType, product, version, env, sourceId, status));
    }

    @GetMapping("/anomalies")
    public List<AnomalyView> anomalies(@RequestParam(required = false) String status) {
        return gateway.anomalies(status);
    }

    @PostMapping("/anomalies/{id}/resolve")
    public AnomalyView resolveAnomaly(@PathVariable Long id) {
        return gateway.resolveAnomaly(id);
    }

    @GetMapping("/materials/{id}/grants")
    public List<GrantView> grants(@PathVariable String id) {
        return gateway.materialGrants(id);
    }

    @PostMapping("/materials/{id}/grants")
    public GrantView addGrant(@PathVariable String id, @RequestBody GrantRequest req) {
        return gateway.addGrant(id, req.subjectType(), req.subjectId(), req.permission());
    }

    @DeleteMapping("/materials/{id}/grants/{grantId}")
    public void removeGrant(@PathVariable String id, @PathVariable Long grantId) {
        gateway.removeGrant(id, grantId);
    }

    private static IngestCommand toCommand(SubmitRequest r) {
        return new IngestCommand(r.protocolVersion(), r.sourceType(), r.sourceInstanceId(),
                r.submissionKey(), r.sourceRecordId(), r.sourceRevision(), r.title(), r.format(),
                r.content(), null, null, null, r.sourceUrl(), r.sourceLocation(),
                r.sourceUpdatedAt(), r.collectedAt(), r.businessDomains(), r.contentTypes(),
                r.valueSource(), r.tags(), r.accessMode(), r.sensitivity(), r.projectId(),
                r.sourceFields(), r.maintainer(), r.analysisTemplateVersionId());
    }

    private static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    public record GrantRequest(String subjectType, String subjectId, String permission) {
    }
}
