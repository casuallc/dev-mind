package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.knowledge.config.KnowledgeCipher;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.CursorUpdateRequest;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.MappingRequest;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.SourceUpsertRequest;
import com.devmind.knowledge.dto.KnowledgeViews.SourceInstanceView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceTestView;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.plugin.KnowledgePluginRegistry;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-07 来源实例管理：凭据加密/脱敏、必填与未知键校验、游标策略显式化、删除保护。
 * 仓储 Mockito 桩 + 内存列表模拟；加密走真实 KnowledgeCipher。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class KnowledgeSourceServiceTest {

    @Mock KnowledgeSourceInstanceRepository sources;
    @Mock KnowledgeMaterialRepository materials;
    @Mock KnowledgeBusinessDomainRepository domains;
    @Mock KnowledgeContentTypeRepository contentTypes;
    @Mock KnowledgeAuditService audit;

    private KnowledgeSourceService service;
    private final List<KnowledgeSourceInstanceEntity> store = new ArrayList<>();

    /** 带一个 SECRET 与一个必填字段的测试插件。 */
    private static KnowledgeCollectionPlugin demoPlugin() {
        return new KnowledgeCollectionPlugin() {
            @Override
            public String pluginId() {
                return "demo";
            }

            @Override
            public String version() {
                return "1";
            }

            @Override
            public List<CollectionContracts.ConfigField> configSchema() {
                return List.of(
                        CollectionContracts.ConfigField.string("baseUrl", "地址", true),
                        CollectionContracts.ConfigField.secret("token", "访问令牌", true));
            }

            @Override
            public CollectionContracts.TestResult testConnection(Map<String, String> config) {
                return "bad".equals(config.get("token"))
                        ? CollectionContracts.TestResult.fail("令牌无效")
                        : CollectionContracts.TestResult.ok("连接成功");
            }

            @Override
            public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
                return new CollectionContracts.PreviewResult(List.of(), false, null);
            }

            @Override
            public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
                return new CollectionContracts.CollectResult(List.of(), false);
            }
        };
    }

    @BeforeEach
    void setUp() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        KnowledgeProperties props = new KnowledgeProperties();
        props.setCryptoKey(Base64.getEncoder().encodeToString(key));
        IdentityService identity = mock(IdentityService.class);
        when(identity.currentActor()).thenReturn("tester");
        when(sources.save(any())).thenAnswer(inv -> {
            KnowledgeSourceInstanceEntity e = inv.getArgument(0);
            store.removeIf(x -> x.getId().equals(e.getId()));
            store.add(e);
            return e;
        });
        org.mockito.Mockito.doAnswer(inv -> {
            store.removeIf(x -> x.getId().equals(((KnowledgeSourceInstanceEntity) inv.getArgument(0)).getId()));
            return null;
        }).when(sources).delete(any());
        lenient().when(sources.findById(any())).thenAnswer(inv -> store.stream()
                .filter(x -> x.getId().equals(inv.getArgument(0))).findFirst());
        lenient().when(sources.findAll()).thenAnswer(inv -> new ArrayList<>(store));
        lenient().when(sources.findByPluginIdAndSourceKey(any(), any())).thenAnswer(inv -> store.stream()
                .filter(x -> x.getPluginId().equals(inv.getArgument(0))
                        && x.getSourceKey().equals(inv.getArgument(1)))
                .findFirst());
        service = new KnowledgeSourceService(sources, materials, domains, contentTypes,
                new KnowledgePluginRegistry(List.of(demoPlugin())),
                new KnowledgeCipher(props), props, audit, identity, JsonMapper.shared());
    }

    private SourceUpsertRequest upsert(Map<String, String> config) {
        return new SourceUpsertRequest("demo", null, "main", "演示来源", null, null, null,
                null, null, null, null, config, null);
    }

    @Test
    void createEncryptsSecretAndMasksView() {
        SourceInstanceView view = service.create(upsert(Map.of("baseUrl", "http://x", "token", "s3cret")));
        assertThat(view.hasSecrets()).isTrue();
        assertThat(view.configJson()).contains(KnowledgeSourceService.SECRET_MASK);
        assertThat(view.configJson()).doesNotContain("s3cret");
        KnowledgeSourceInstanceEntity stored = store.get(0);
        assertThat(stored.getConfigJson()).contains("enc1:");
        assertThat(stored.getConfigJson()).doesNotContain("s3cret");
        // 解密回路可用
        assertThat(service.decryptedConfig(stored).get("token")).isEqualTo("s3cret");
    }

    @Test
    void createRejectsUnknownKeyMissingRequiredAndDuplicate() {
        assertThatThrownBy(() -> service.create(upsert(Map.of("baseUrl", "http://x", "token", "t", "ghost", "1"))))
                .isInstanceOf(DevMindException.class).hasMessageContaining("ghost");
        assertThatThrownBy(() -> service.create(upsert(Map.of("baseUrl", "http://x"))))
                .isInstanceOf(DevMindException.class).hasMessageContaining("token");
        service.create(upsert(Map.of("baseUrl", "http://x", "token", "t")));
        assertThatThrownBy(() -> service.create(upsert(Map.of("baseUrl", "http://y", "token", "t"))))
                .isInstanceOf(DevMindException.class).hasMessageContaining("已存在");
        assertThatThrownBy(() -> service.create(
                new SourceUpsertRequest("ghost-plugin", null, "k", "n", null, null, null,
                        null, null, null, null, Map.of(), null)))
                .isInstanceOf(DevMindException.class).hasMessageContaining("插件不存在");
    }

    @Test
    void updateKeepsSecretOnMaskAndRequiresCursorPolicyOnScopeChange() {
        SourceInstanceView created = service.create(upsert(Map.of("baseUrl", "http://x", "token", "s3cret")));
        String id = created.id();
        String storedConfig = store.get(0).getConfigJson();

        // 掩码回传 = 保留密文；配置语义未变 → 不要求 cursorPolicy
        SourceInstanceView kept = service.update(id, new SourceUpsertRequest(null, null, null, "改名", null,
                null, null, null, null, null, null,
                Map.of("baseUrl", "http://x", "token", KnowledgeSourceService.SECRET_MASK), null));
        assertThat(kept.name()).isEqualTo("改名");
        assertThat(kept.configVersion()).isEqualTo(1);
        assertThat(store.get(0).getConfigJson()).isEqualTo(storedConfig);

        // 配置语义变化必须显式 cursorPolicy
        assertThatThrownBy(() -> service.update(id, new SourceUpsertRequest(null, null, null, "改名", null,
                null, null, null, null, null, null,
                Map.of("baseUrl", "http://y", "token", KnowledgeSourceService.SECRET_MASK), null)))
                .isInstanceOf(DevMindException.class).hasMessageContaining("cursorPolicy");

        SourceInstanceView reset = service.update(id, new SourceUpsertRequest(null, null, null, "改名", null,
                null, null, null, null, null, null,
                Map.of("baseUrl", "http://y", "token", KnowledgeSourceService.SECRET_MASK), "RESET"));
        assertThat(reset.configVersion()).isEqualTo(2);
        assertThat(reset.syncCursor()).isNull();
    }

    @Test
    void updateWithNullConfigLeavesItUntouched() {
        SourceInstanceView created = service.create(upsert(Map.of("baseUrl", "http://x", "token", "s3cret")));
        SourceInstanceView view = service.update(created.id(),
                new SourceUpsertRequest(null, null, null, "只改名", null, null, null,
                        null, null, null, null, null, null));
        assertThat(view.configVersion()).isEqualTo(1);
        assertThat(service.decryptedConfig(store.get(0)).get("token")).isEqualTo("s3cret");
    }

    @Test
    void deleteProtection() {
        assertThatThrownBy(() -> service.delete(KnowledgeSourceInstanceEntity.MANUAL_ID))
                .isInstanceOf(DevMindException.class);
        SourceInstanceView created = service.create(upsert(Map.of("baseUrl", "http://x", "token", "t")));
        when(materials.countBySourceInstanceId(created.id())).thenReturn(2L);
        assertThatThrownBy(() -> service.delete(created.id()))
                .isInstanceOf(DevMindException.class).hasMessageContaining("停用");
        when(materials.countBySourceInstanceId(created.id())).thenReturn(0L);
        service.delete(created.id());
        assertThat(store).isEmpty();
    }

    @Test
    void cursorUpdateRequiresReason() {
        SourceInstanceView created = service.create(upsert(Map.of("baseUrl", "http://x", "token", "t")));
        assertThatThrownBy(() -> service.updateCursor(created.id(), new CursorUpdateRequest("c1", " ")))
                .isInstanceOf(DevMindException.class).hasMessageContaining("reason");
        SourceInstanceView view = service.updateCursor(created.id(), new CursorUpdateRequest("c1", "人工对齐"));
        assertThat(view.syncCursor()).isEqualTo("c1");
    }

    @Test
    void testConnectionFailureReturnsViewNotThrow() {
        SourceInstanceView created = service.create(upsert(Map.of("baseUrl", "http://x", "token", "bad")));
        SourceTestView result = service.test(created.id());
        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("令牌无效");
    }

    @Test
    void mappingValidation() {
        assertThatThrownBy(() -> service.create(new SourceUpsertRequest("demo", null, "m1", "n", null,
                null, null, null, null, null,
                new MappingRequest(List.of("NOSUCH"), List.of(), null),
                Map.of("baseUrl", "http://x", "token", "t"), null)))
                .isInstanceOf(DevMindException.class).hasMessageContaining("业务领域");
    }
}
