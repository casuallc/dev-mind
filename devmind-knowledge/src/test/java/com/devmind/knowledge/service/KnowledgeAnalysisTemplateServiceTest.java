package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.model.ModelEndpointProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.AnalysisStepRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.PublishRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateCreateRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisCommands.TemplateVersionRequest;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateDetailView;
import com.devmind.knowledge.dto.KnowledgeAnalysisViews.AnalysisTemplateVersionView;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateEntity;
import com.devmind.knowledge.model.KnowledgeAnalysisTemplateVersionEntity;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.plugin.AnalysisContracts;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPlugin;
import com.devmind.knowledge.plugin.KnowledgeAnalysisPluginRegistry;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateRepository;
import com.devmind.knowledge.repo.KnowledgeAnalysisTemplateVersionRepository;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-10 分析模板：模板身份/版本化、步骤依赖与输入类型校验、AI 步骤发布时的
 * 执行端能力校验。仓储用内存列表桩，插件用测试实现。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeAnalysisTemplateServiceTest {

    @Mock KnowledgeAnalysisTemplateRepository templates;
    @Mock KnowledgeAnalysisTemplateVersionRepository versions;
    @Mock KnowledgeBusinessDomainRepository domains;
    @Mock KnowledgeContentTypeRepository contentTypes;
    @Mock ObjectProvider<ModelEndpointProvider> endpointProvider;

    private final List<KnowledgeAnalysisTemplateEntity> templateStore = new ArrayList<>();
    private final List<KnowledgeAnalysisTemplateVersionEntity> versionStore = new ArrayList<>();
    private KnowledgeAnalysisTemplateService service;
    private ModelEndpointProvider provider;

    private static final KnowledgeAnalysisPlugin STRUCTURED = plugin("demo-structured", "1",
            AnalysisContracts.TYPE_STRUCTURED, List.of(AnalysisContracts.INPUT_TEXT),
            List.of(AnalysisContracts.OUTPUT_ANALYSIS), List.of(), List.of());

    private static final KnowledgeAnalysisPlugin AI = plugin("demo-ai", "1",
            AnalysisContracts.TYPE_AI, List.of(AnalysisContracts.INPUT_TEXT, AnalysisContracts.INPUT_OUTLINE),
            List.of(AnalysisContracts.OUTPUT_SUMMARY), List.of(), List.of());

    private static final KnowledgeAnalysisPlugin DEPENDENT = plugin("demo-dependent", "1",
            AnalysisContracts.TYPE_STRUCTURED, List.of(AnalysisContracts.OUTPUT_ANALYSIS),
            List.of(AnalysisContracts.OUTPUT_CANDIDATES), List.of("demo-structured"), List.of());

    private static final KnowledgeAnalysisPlugin IMPOSSIBLE_INPUT = plugin("demo-bad-input", "1",
            AnalysisContracts.TYPE_STRUCTURED, List.of("MAGIC"), List.of("X"), List.of(), List.of());

    private static UnknownInputPluginWithMissingDep missingDep() {
        return new UnknownInputPluginWithMissingDep();
    }

    @BeforeEach
    void setUp() {
        lenient().when(templates.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisTemplateEntity e = inv.getArgument(0);
            templateStore.removeIf(x -> x.getId().equals(e.getId()));
            templateStore.add(e);
            return e;
        });
        lenient().when(templates.findById(any())).thenAnswer(inv -> templateStore.stream()
                .filter(x -> x.getId().equals(inv.getArgument(0))).findFirst());
        lenient().when(templates.findByTemplateKey(any())).thenAnswer(inv -> templateStore.stream()
                .filter(x -> x.getTemplateKey().equals(inv.getArgument(0))).findFirst());
        lenient().when(templates.findAllByOrderByUpdatedAtDesc())
                .thenAnswer(inv -> new ArrayList<>(templateStore));

        lenient().when(versions.save(any())).thenAnswer(inv -> {
            KnowledgeAnalysisTemplateVersionEntity e = inv.getArgument(0);
            versionStore.removeIf(x -> x.getId().equals(e.getId()));
            versionStore.add(e);
            return e;
        });
        lenient().when(versions.findById(any())).thenAnswer(inv -> versionStore.stream()
                .filter(x -> x.getId().equals(inv.getArgument(0))).findFirst());
        lenient().when(versions.findByTemplateIdOrderByVersionDesc(any())).thenAnswer(inv -> versionStore.stream()
                .filter(x -> x.getTemplateId().equals(inv.getArgument(0)))
                .sorted((a, b) -> Integer.compare(b.getVersion(), a.getVersion())).toList());
        lenient().when(versions.findFirstByTemplateIdOrderByVersionDesc(any())).thenAnswer(inv -> versionStore.stream()
                .filter(x -> x.getTemplateId().equals(inv.getArgument(0)))
                .max((a, b) -> Integer.compare(a.getVersion(), b.getVersion())));
        lenient().when(versions.findFirstByTemplateIdAndStatusOrderByVersionDesc(any(), any()))
                .thenAnswer(inv -> versionStore.stream()
                        .filter(x -> x.getTemplateId().equals(inv.getArgument(0))
                                && x.getStatus().equals(inv.getArgument(1)))
                        .max((a, b) -> Integer.compare(a.getVersion(), b.getVersion())));

        lenient().when(domains.findById(any())).thenAnswer(inv -> "TECH".equals(inv.getArgument(0))
                ? Optional.of(new KnowledgeBusinessDomainEntity("TECH", "技术", 10)) : Optional.empty());
        lenient().when(contentTypes.findById(any())).thenAnswer(inv -> "GUIDE".equals(inv.getArgument(0))
                ? Optional.of(new KnowledgeContentTypeEntity("GUIDE", "操作指南", 10)) : Optional.empty());

        provider = org.mockito.Mockito.mock(ModelEndpointProvider.class);
        lenient().when(provider.defaultEndpoint(ModelEndpointView.KIND_CHAT)).thenReturn(Optional.of(
                new ModelEndpointView(1L, ModelEndpointView.KIND_CHAT, ModelEndpointView.PROVIDER_OPENAI,
                        "测试对话", "http://localhost", "k", "m", null, 30, 1, null, null)));
        lenient().when(provider.activeEndpoint(9L)).thenReturn(Optional.empty());
        lenient().when(endpointProvider.getIfAvailable()).thenReturn(provider);

        service = new KnowledgeAnalysisTemplateService(templates, versions, domains, contentTypes,
                new KnowledgeAnalysisPluginRegistry(List.of(STRUCTURED, AI, DEPENDENT, IMPOSSIBLE_INPUT,
                        missingDep())),
                endpointProvider, JsonMapper.shared());
    }

    // ---------------- 创建 / 版本化 ----------------

    @Test
    void createBuildsDraftVersionOneWithOrderedSteps() {
        AnalysisTemplateDetailView detail = service.create(createRequest("tpl-one", List.of(step("s1", "demo-structured"))),
                "admin");

        assertThat(detail.template().templateKey()).isEqualTo("tpl-one");
        assertThat(detail.template().latestVersion()).isEqualTo(1);
        assertThat(detail.template().publishedVersion()).isNull();
        assertThat(detail.versions()).hasSize(1);
        AnalysisTemplateVersionView version = detail.versions().get(0);
        assertThat(version.version()).isEqualTo(1);
        assertThat(version.status()).isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
        assertThat(version.steps()).hasSize(1);
        assertThat(version.steps().get(0).order()).isEqualTo(1);
        assertThat(version.steps().get(0).pluginType()).isEqualTo(AnalysisContracts.TYPE_STRUCTURED);
        assertThat(version.steps().get(0).timeoutSeconds()).isEqualTo(300);
        assertThat(version.steps().get(0).maxAttempts()).isEqualTo(1);
    }

    @Test
    void duplicateTemplateKeyConflicts() {
        service.create(createRequest("tpl-dup", List.of(step("s1", "demo-structured"))), "admin");
        assertThatThrownBy(() -> service.create(
                createRequest("tpl-dup", List.of(step("s1", "demo-structured"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("已存在");
    }

    @Test
    void invalidTemplateKeyRejected() {
        assertThatThrownBy(() -> service.create(
                createRequest("Bad_Key", List.of(step("s1", "demo-structured"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("模板标识非法");
    }

    @Test
    void unknownPluginRejected() {
        assertThatThrownBy(() -> service.create(
                createRequest("tpl-unknown", List.of(step("s1", "no-such-plugin"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("未注册");
    }

    @Test
    void dependentStepRequiresItsInputToBeProduced() {
        assertThatThrownBy(() -> service.create(
                createRequest("tpl-dep", List.of(step("s1", "demo-dependent"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("需要输入 ANALYSIS_JSON");
    }

    @Test
    void requiredPluginMustAppearEarlier() {
        assertThatThrownBy(() -> service.create(
                createRequest("tpl-dep-missing", List.of(step("s1", "demo-missing-dep"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("依赖插件 never-registered");
    }

    @Test
    void inputTypeMustBeProducedEarlier() {
        assertThatThrownBy(() -> service.create(
                createRequest("tpl-input", List.of(step("s1", "demo-bad-input"))), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("需要输入 MAGIC");
    }

    @Test
    void dependencySatisfiedByEarlierStep() {
        AnalysisTemplateDetailView detail = service.create(createRequest("tpl-chain",
                List.of(step("s1", "demo-structured"), step("s2", "demo-dependent"))), "admin");
        assertThat(detail.versions().get(0).steps()).hasSize(2);
        assertThat(detail.versions().get(0).steps().get(1).order()).isEqualTo(2);
    }

    @Test
    void versionIncrementsAndStaysDraft() {
        AnalysisTemplateDetailView detail = service.create(
                createRequest("tpl-ver", List.of(step("s1", "demo-structured"))), "admin");
        String templateId = detail.template().id();
        AnalysisTemplateVersionView v2 = service.createVersion(templateId,
                new TemplateVersionRequest(List.of("TECH"), List.of("GUIDE"),
                        List.of(step("s1", "demo-structured"), step("s2", "demo-ai")), "加 AI 摘要"),
                "admin");
        assertThat(v2.version()).isEqualTo(2);
        assertThat(v2.status()).isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
        assertThat(service.getTemplate(templateId).versions()).hasSize(2);
    }

    @Test
    void unknownConfigKeyRejected() {
        AnalysisStepRequest bad = new AnalysisStepRequest("s1", "坏配置", "demo-structured", "1",
                Map.of("nope", "x"), null, null, null, null, null);
        assertThatThrownBy(() -> service.create(createRequest("tpl-config", List.of(bad)), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("未声明");
    }

    @Test
    void unknownClassificationRejected() {
        TemplateCreateRequest req = new TemplateCreateRequest("tpl-cls", "分类模板", null,
                List.of("NOPE"), List.of("GUIDE"), List.of(step("s1", "demo-structured")));
        assertThatThrownBy(() -> service.create(req, "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("业务领域编码不存在");
    }

    // ---------------- 发布 ----------------

    @Test
    void publishStructuredTemplateSucceeds() {
        AnalysisTemplateDetailView detail = service.create(
                createRequest("tpl-pub", List.of(step("s1", "demo-structured"))), "admin");
        String versionId = detail.versions().get(0).id();

        AnalysisTemplateVersionView published = service.publish(versionId, new PublishRequest("首次发布"), "admin");
        assertThat(published.status()).isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
        assertThat(published.publishedBy()).isEqualTo("admin");
        assertThat(published.publishedAt()).isNotNull();
        assertThat(published.note()).isEqualTo("首次发布");
        assertThat(service.getTemplate(detail.template().id()).template().publishedVersion()).isEqualTo(1);

        // 幂等：重复发布不改变发布人/时间
        AnalysisTemplateVersionView again = service.publish(versionId, null, "other");
        assertThat(again.publishedBy()).isEqualTo("admin");
    }

    @Test
    void publishAiTemplateFailsWithoutDefaultEndpoint() {
        when(provider.defaultEndpoint(ModelEndpointView.KIND_CHAT)).thenReturn(Optional.empty());
        AnalysisTemplateDetailView detail = service.create(
                createRequest("tpl-ai-noep", List.of(step("s1", "demo-structured"), step("s2", "demo-ai"))),
                "admin");
        assertThatThrownBy(() -> service.publish(detail.versions().get(0).id(), null, "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("未配置默认对话模型端点");
        assertThat(service.getTemplate(detail.template().id()).versions().get(0).status())
                .isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_DRAFT);
    }

    @Test
    void publishAiTemplateSucceedsWithDefaultEndpoint() {
        AnalysisTemplateDetailView detail = service.create(
                createRequest("tpl-ai-ok", List.of(step("s1", "demo-structured"), step("s2", "demo-ai"))),
                "admin");
        AnalysisTemplateVersionView published = service.publish(detail.versions().get(0).id(), null, "admin");
        assertThat(published.status()).isEqualTo(KnowledgeAnalysisTemplateVersionEntity.STATUS_PUBLISHED);
    }

    @Test
    void publishAiTemplateFailsWhenPinnedEndpointMissing() {
        AnalysisStepRequest ai = new AnalysisStepRequest("s2", "AI", "demo-ai", "1", Map.of(),
                null, null, null, "MODEL", 9L);
        AnalysisTemplateDetailView detail = service.create(createRequest("tpl-ai-pinned",
                List.of(step("s1", "demo-structured"), ai)), "admin");
        assertThatThrownBy(() -> service.publish(detail.versions().get(0).id(), null, "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("指定的模型端点不存在或已停用");
    }

    @Test
    void runnerRouteRejectedForM2() {
        AnalysisStepRequest ai = new AnalysisStepRequest("s1", "AI", "demo-ai", "1", Map.of(),
                null, null, null, "RUNNER", null);
        assertThatThrownBy(() -> service.create(createRequest("tpl-runner", List.of(ai)), "admin"))
                .isInstanceOf(DevMindException.class)
                .hasMessageContaining("仅支持模型直连");
    }

    // ---------------- 测试设施 ----------------

    private static TemplateCreateRequest createRequest(String key, List<AnalysisStepRequest> steps) {
        return new TemplateCreateRequest(key, "模板 " + key, "描述", List.of("TECH"), List.of("GUIDE"), steps);
    }

    private static AnalysisStepRequest step(String key, String pluginId) {
        return new AnalysisStepRequest(key, key, pluginId, "1", Map.of(), null, null, null, null, null);
    }

    private static KnowledgeAnalysisPlugin plugin(String id, String version, String type,
                                                  List<String> requiredInputs, List<String> produced,
                                                  List<String> requiredPlugins, List<String> ignored) {
        return new KnowledgeAnalysisPlugin() {
            @Override
            public String pluginId() {
                return id;
            }

            @Override
            public String version() {
                return version;
            }

            @Override
            public String type() {
                return type;
            }

            @Override
            public List<String> requiredInputs() {
                return requiredInputs;
            }

            @Override
            public List<String> producedOutputs() {
                return produced;
            }

            @Override
            public List<String> requiredPlugins() {
                return requiredPlugins;
            }
        };
    }

    /** 依赖未出现插件（用于校验 requiredPlugins 的第二条路径）。 */
    private static final class UnknownInputPluginWithMissingDep implements KnowledgeAnalysisPlugin {
        @Override
        public String pluginId() {
            return "demo-missing-dep";
        }

        @Override
        public String version() {
            return "1";
        }

        @Override
        public String type() {
            return AnalysisContracts.TYPE_STRUCTURED;
        }

        @Override
        public List<String> requiredPlugins() {
            return List.of("never-registered");
        }
    }
}
