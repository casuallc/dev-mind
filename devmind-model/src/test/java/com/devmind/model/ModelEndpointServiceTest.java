package com.devmind.model;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.model.ModelEndpointUsageProvider;
import com.devmind.common.model.ModelEndpointView;
import com.devmind.model.config.ModelProperties;
import com.devmind.model.dto.ModelEndpointApiView;
import com.devmind.model.dto.ModelEndpointRequest;
import com.devmind.model.repo.ModelEndpointRepository;
import java.lang.reflect.RecordComponent;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CAP-48 FR-01/04 端点服务：字段校验、凭据"留空不改"、默认端点唯一、删除保护（含引用方查询
 * 失败时的 fail-closed 行为）、按 kind 的默认端点解析。repo 用 mock，不拉 Spring 上下文。
 *
 * <p>CAP-116：EMBEDDING 不可新建、不可设默认；存量记录仍可更新/删除（{@link #stored} 默认造的就是
 * 这种存量向量端点，正好覆盖"存量可改"路径）。</p>
 */
class ModelEndpointServiceTest {

    private ModelEndpointRepository repo;
    private ModelCipher cipher;
    private ModelEndpointService service;
    private ModelEndpointUsageProvider usageProvider;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        ModelProperties props = new ModelProperties();
        props.setCryptoKey("test-master-key");
        cipher = new ModelCipher(props);
        cipher.init();

        repo = mock(ModelEndpointRepository.class);
        usageProvider = mock(ModelEndpointUsageProvider.class);
        ObjectProvider<ModelEndpointUsageProvider> usages = mock(ObjectProvider.class);
        lenient().when(usages.orderedStream()).thenReturn(Stream.of(usageProvider));
        lenient().when(usageProvider.usagesOf(anyLong())).thenReturn(List.of());

        // 真 TransactionTemplate + 桩事务管理器：让 test() 的探测写回真的执行到
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        lenient().when(tm.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        service = new ModelEndpointService(repo, cipher, new TransactionTemplate(tm), usages);
        lenient().when(repo.save(any())).thenAnswer(inv -> {
            ModelEndpointEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(1L);
            }
            return e;
        });
    }

    /** 造一个存量 EMBEDDING 端点（CAP-116 已停用、不可新建但可改可删）并挂到 repo.findById 上 */
    private ModelEndpointEntity stored(long id, String provider, boolean isDefault, String status) {
        return stored(id, ModelEndpointEntity.KIND_EMBEDDING, provider, isDefault, status);
    }

    private ModelEndpointEntity stored(long id, String kind, String provider, boolean isDefault, String status) {
        ModelEndpointEntity e = new ModelEndpointEntity();
        e.setId(id);
        e.setKind(kind);
        e.setName("端点" + id);
        e.setProvider(provider);
        e.setModel(ModelEndpointEntity.KIND_CHAT.equals(kind) ? "gpt-4o-mini" : "bge-m3");
        e.setBaseUrl(ModelEndpointEntity.PROVIDER_MOCK.equals(provider)
                ? null : "https://api.example.com/v1");
        e.setStatus(status);
        e.setDefault(isDefault);
        e.setTimeoutSeconds(30);
        e.setBatchSize(32);
        Instant now = Instant.now();
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        lenient().when(repo.findById(id)).thenReturn(Optional.of(e));
        return e;
    }

    // ---------------- 字段校验 ----------------

    @Test
    void rejectsKindRerank() {
        ModelEndpointRequest req = new ModelEndpointRequest("RERANK", "重排端点", "openai-compatible",
                "https://api.example.com/v1", "sk-abc", "bge-reranker", null, null, null, null, null);

        DevMindException ex = assertThrows(DevMindException.class, () -> service.create(req));
        assertEquals(400, ex.getErrorCode().getStatus());
        assertTrue(ex.getMessage().contains("RERANK"), ex.getMessage());
    }

    @Test
    void rejectsUnknownProvider() {
        ModelEndpointRequest req = new ModelEndpointRequest("CHAT", "X", "ollama",
                "https://api.example.com/v1", null, "gpt", null, null, null, null, null);

        assertThrows(DevMindException.class, () -> service.create(req));
    }

    @Test
    void rejectsBlankName() {
        ModelEndpointRequest req = new ModelEndpointRequest("CHAT", "  ", "mock",
                null, null, null, null, null, null, null, null);

        assertTrue(assertThrows(DevMindException.class, () -> service.create(req))
                .getMessage().contains("name"));
    }

    @Test
    void rejectsEmbeddingKindOnCreate() {
        ModelEndpointRequest req = new ModelEndpointRequest("EMBEDDING", "向量", "openai-compatible",
                "https://api.example.com/v1", null, "bge-m3", null, null, null, null, null);

        DevMindException ex = assertThrows(DevMindException.class, () -> service.create(req));

        assertEquals(400, ex.getErrorCode().getStatus());
        assertTrue(ex.getMessage().contains("EMBEDDING"), ex.getMessage());
        assertTrue(ex.getMessage().contains("下线"), "提示要说明去向量化的来由: " + ex.getMessage());
    }

    @Test
    void openAiRequiresBaseUrlThenModelThenHttpScheme() {
        ModelEndpointRequest noUrl = new ModelEndpointRequest("CHAT", "X", "openai-compatible",
                "", null, "gpt", null, null, null, null, null);
        assertTrue(assertThrows(DevMindException.class, () -> service.create(noUrl))
                .getMessage().contains("baseUrl"));

        ModelEndpointRequest noModel = new ModelEndpointRequest("CHAT", "X", "openai-compatible",
                "https://api.example.com/v1", null, "", null, null, null, null, null);
        assertTrue(assertThrows(DevMindException.class, () -> service.create(noModel))
                .getMessage().contains("model"));

        ModelEndpointRequest badScheme = new ModelEndpointRequest("CHAT", "X", "openai-compatible",
                "file:///etc/passwd", null, "gpt", null, null, null, null, null);
        assertTrue(assertThrows(DevMindException.class, () -> service.create(badScheme))
                .getMessage().contains("http"));
    }

    @Test
    void rejectsOutOfRangeTimeout() {
        ModelEndpointRequest slow = new ModelEndpointRequest("CHAT", "X", "openai-compatible",
                "https://api.example.com/v1", null, "gpt", 9999, null, null, null, null);
        assertTrue(assertThrows(DevMindException.class, () -> service.create(slow))
                .getMessage().contains("timeoutSeconds"));
    }

    @Test
    void legacyEmbeddingUpdateStillValidatesVectorOnlyFields() {
        // 存量 EMBEDDING 记录可更新（CAP-116 只拦新建），其向量语义字段仍按旧口径校验
        stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);

        assertTrue(assertThrows(DevMindException.class, () -> service.update(1L,
                        new ModelEndpointRequest(null, null, null, null, null, null, null, 0, null, null, null)))
                .getMessage().contains("batchSize"));
        assertTrue(assertThrows(DevMindException.class, () -> service.update(1L,
                        new ModelEndpointRequest(null, null, null, null, null, null, null, null, 0, null, null)))
                .getMessage().contains("topK"));
        assertTrue(assertThrows(DevMindException.class, () -> service.update(1L,
                        new ModelEndpointRequest(null, null, null, null, null, null, null, null, null, 1.5, null)))
                .getMessage().contains("threshold"));
    }

    @Test
    void rejectsUnknownStatus() {
        ModelEndpointRequest req = new ModelEndpointRequest("CHAT", "X", "mock",
                null, null, null, null, null, null, null, "paused");

        assertTrue(assertThrows(DevMindException.class, () -> service.create(req))
                .getMessage().contains("status"));
    }

    @Test
    void mockProviderNeedsNoTransportAndStaysNonDefault() {
        ModelEndpointRequest req = new ModelEndpointRequest("CHAT", "内置 Mock", "mock",
                null, null, null, null, null, null, null, null);

        ModelEndpointApiView view = service.create(req);

        assertEquals(ModelEndpointEntity.PROVIDER_MOCK, view.provider());
        assertNull(view.baseUrl());
        assertNull(view.dimensions(), "CAP-116 起没有任何写入维度的路径，新建必须为空");
        assertFalse(view.hasApiKey());
        assertEquals(ModelEndpointEntity.STATUS_ACTIVE, view.status(), "未传 status 应落 active");
        assertFalse(view.isDefault(), "新建端点不应自动成为平台默认");
    }

    // ---------------- 凭据与局部更新 ----------------

    @Test
    void updateKeepsExistingApiKeyWhenBlank() {
        // 存量 EMBEDDING 记录（CAP-116 已停用）仍可更新名称/凭据
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);
        e.setApiKeyEnc(cipher.encrypt("sk-original"));

        ModelEndpointApiView view = service.update(1L, new ModelEndpointRequest("EMBEDDING", "改名",
                "openai-compatible", "https://api.example.com/v1", "   ", "bge-m3",
                null, null, null, null, null));

        assertTrue(view.hasApiKey());
        assertEquals("sk-original", cipher.decrypt(e.getApiKeyEnc()), "apiKey 留空应保持原密钥不变");
        assertEquals("改名", view.name());
    }

    @Test
    void updateReplacesApiKeyWhenProvided() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);
        e.setApiKeyEnc(cipher.encrypt("sk-original"));

        service.update(1L, new ModelEndpointRequest("EMBEDDING", null, null,
                null, "sk-new", null, null, null, null, null, null));

        assertEquals("sk-new", cipher.decrypt(e.getApiKeyEnc()));
    }

    @Test
    void updateKeepsTransportAndAppliesOverridesWhenBlank() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);

        ModelEndpointApiView view = service.update(1L, new ModelEndpointRequest("EMBEDDING", null,
                null, null, null, null, 90, 8, 5, 0.3, null));

        assertEquals("https://api.example.com/v1", view.baseUrl(), "baseUrl 留空应沿用旧值");
        assertEquals("bge-m3", view.model(), "model 留空应沿用旧值");
        assertEquals(90, view.timeoutSeconds());
        assertEquals(8, view.batchSize());
        assertEquals(5, view.topK());
        assertEquals(0.3, view.threshold());
    }

    @Test
    void rejectsKindChangeOnUpdate() {
        stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);

        ModelEndpointRequest req = new ModelEndpointRequest("CHAT", "X", null, null, null, null,
                null, null, null, null, null);

        assertThrows(DevMindException.class, () -> service.update(1L, req));
    }

    // ---------------- FR-11 通用模型（CHAT） ----------------

    @Test
    void chatEndpointDropsVectorOnlyFields() {
        // 向量语义字段即使带越界值也不报错——它们对 CHAT 没有意义，只当没传
        ModelEndpointApiView view = service.create(new ModelEndpointRequest("chat", "通用模型",
                "openai-compatible", "https://api.example.com/v1", "sk-abc", "gpt-4o-mini",
                60, 999, 0, 1.5, null));

        assertEquals(ModelEndpointEntity.KIND_CHAT, view.kind(), "kind 不区分大小写");
        assertEquals(60, view.timeoutSeconds(), "超时对两种类型都有意义");
        assertNull(view.topK(), "对话端点不吃检索参数");
        assertNull(view.threshold());
        assertEquals(32, view.batchSize(), "batchSize 列 NOT NULL：保留默认值但不使用");
        assertNull(view.dimensions(), "CAP-116 起没有任何写入维度的路径");
    }

    @Test
    void chatUpdateClearsLegacyVectorOverrides() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.KIND_CHAT,
                ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);
        e.setTopK(9);
        e.setThreshold(0.7);

        ModelEndpointApiView view = service.update(1L, new ModelEndpointRequest(null, null, null,
                null, null, null, null, null, null, null, null));

        assertNull(view.topK(), "遗留覆盖值要清掉，否则界面会显示一个对对话端点不生效的检索参数");
        assertNull(view.threshold());
        assertNull(e.getTopK());
    }

    @Test
    void chatDefaultIsTrackedSeparatelyFromEmbeddingDefault() {
        stored(2L, ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);

        service.setDefault(2L);

        // 同类型内才互斥：设对话默认不能把向量默认端点摘掉
        verify(repo).clearDefaultExcept(eq(ModelEndpointEntity.KIND_CHAT), eq(2L), any(Instant.class));
    }

    @Test
    void updateOnMissingEndpointIs404() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.update(404L, new ModelEndpointRequest(null, "X", null, null, null,
                        null, null, null, null, null, null)));

        assertEquals(404, ex.getErrorCode().getStatus());
    }

    // ---------------- 平台默认唯一性 ----------------

    @Test
    void setDefaultClearsOldDefaultInSameTransaction() {
        stored(1L, ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);

        ModelEndpointApiView view = service.setDefault(1L);

        verify(repo).clearDefaultExcept(eq(ModelEndpointEntity.KIND_CHAT), eq(1L), any(Instant.class));
        assertTrue(view.isDefault());
    }

    @Test
    void setDefaultRejectsDisabledEndpoint() {
        stored(1L, ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_DISABLED);

        assertThrows(DevMindException.class, () -> service.setDefault(1L));
        verify(repo, never()).clearDefaultExcept(anyString(), anyLong(), any(Instant.class));
    }

    @Test
    void setDefaultRejectsLegacyEmbeddingEndpoint() {
        // CAP-116：EMBEDDING 无任何消费方，存量记录保留展示但不再参与默认解析
        stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);

        DevMindException ex = assertThrows(DevMindException.class, () -> service.setDefault(1L));

        assertEquals(409, ex.getErrorCode().getStatus());
        assertTrue(ex.getMessage().contains("下线"), ex.getMessage());
        verify(repo, never()).clearDefaultExcept(anyString(), anyLong(), any(Instant.class));
    }

    @Test
    void disablingDefaultEndpointClearsDefaultFlag() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, true,
                ModelEndpointEntity.STATUS_ACTIVE);

        ModelEndpointApiView view = service.changeStatus(1L, "disabled");

        assertEquals(ModelEndpointEntity.STATUS_DISABLED, view.status());
        assertFalse(view.isDefault(), "停用的端点不应继续显示为平台默认");
        assertFalse(e.isDefault());
    }

    // ---------------- 删除保护 ----------------

    @Test
    void deleteRejectedWhenReferenced() {
        stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);
        when(usageProvider.usagesOf(1L)).thenReturn(List.of("知识库：前端规范", "知识库：运维手册"));

        DevMindException ex = assertThrows(DevMindException.class, () -> service.delete(1L));

        assertEquals(409, ex.getErrorCode().getStatus());
        assertTrue(ex.getMessage().contains("前端规范"), ex.getMessage());
        verify(repo, never()).delete(any());
    }

    @Test
    void deletePassesWhenUnreferenced() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false,
                ModelEndpointEntity.STATUS_ACTIVE);

        service.delete(1L);

        verify(repo).delete(e);
    }

    @Test
    void deleteFailsClosedWhenUsageLookupBreaks() {
        stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, false, ModelEndpointEntity.STATUS_ACTIVE);
        when(usageProvider.usagesOf(1L)).thenThrow(new IllegalStateException("db down"));

        // 引用方查询失败不能变成"删得掉"——否则一次数据库抖动就能删掉正在被引用的端点
        assertThrows(DevMindException.class, () -> service.delete(1L));
        verify(repo, never()).delete(any());
    }

    // ---------------- FR-04 解析（CAP-116 起只剩「按 kind 的平台默认」与「按 id 取活跃端点」两问） ----------------

    @Test
    void lookupsReturnEmptyWhenNothingUsable() {
        when(repo.findFirstByKindAndIsDefaultTrueAndStatus(anyString(), anyString()))
                .thenReturn(Optional.empty());

        assertTrue(service.defaultEndpoint(ModelEndpointView.KIND_CHAT).isEmpty(),
                "无默认端点时必须返回 empty（由调用方降级，不回落 mock）");
        assertTrue(service.activeEndpoint(404L).isEmpty());
    }

    @Test
    void activeEndpointFiltersOutDisabledRecords() {
        stored(7L, ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.PROVIDER_MOCK, false,
                ModelEndpointEntity.STATUS_DISABLED);

        assertTrue(service.activeEndpoint(7L).isEmpty(), "停用端点不参与解析");
    }

    @Test
    void defaultEndpointIsScopedToItsKind() {
        // 默认端点按类型各自唯一（is_default 的唯一性由 setDefault 保证）：查 CHAT 拿到的必须是对话端点
        ModelEndpointEntity chat = stored(12L, ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.PROVIDER_OPENAI,
                true, ModelEndpointEntity.STATUS_ACTIVE);
        when(repo.findFirstByKindAndIsDefaultTrueAndStatus(
                ModelEndpointEntity.KIND_CHAT, ModelEndpointEntity.STATUS_ACTIVE)).thenReturn(Optional.of(chat));

        ModelEndpointView got = service.defaultEndpoint(ModelEndpointView.KIND_CHAT).orElseThrow();

        assertEquals(12L, got.id());
        assertTrue(got.chat(), "CAP-49 的消费方靠 chat() 过滤，kind 得原样带出来");
    }

    @Test
    void defaultEndpointNeverFallsBackAcrossKinds() {
        // 库里哪怕躺着一条「默认」的存量 EMBEDDING（CAP-116 前的历史值），查 CHAT 默认也必须落空
        assertTrue(service.defaultEndpoint(ModelEndpointView.KIND_CHAT).isEmpty(),
                "没配对话默认端点就是没配——拿别的类型的端点去对话是必坏的组合，不许跨类型回落");
    }

    // ---------------- SPI 视图与密钥暴露面 ----------------

    @Test
    void spiViewCarriesDecryptedKeyButHttpViewNeverDoes() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, true,
                ModelEndpointEntity.STATUS_ACTIVE);
        e.setApiKeyEnc(cipher.encrypt("sk-live"));

        assertEquals("sk-live", service.activeEndpoint(1L).orElseThrow().apiKey(),
                "SPI 视图需要明文凭据才能真正发起调用");

        assertTrue(service.get(1L).hasApiKey());
        List<String> names = Arrays.stream(ModelEndpointApiView.class.getRecordComponents())
                .map(RecordComponent::getName).toList();
        assertFalse(names.contains("apiKey"), "HTTP 视图不得有任何明文密钥字段: " + names);
        assertFalse(names.contains("apiKeyEnc"), "HTTP 视图不得回显密文: " + names);
    }

    @Test
    void spiViewSilentlyOmitsBrokenCredential() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, true,
                ModelEndpointEntity.STATUS_ACTIVE);
        e.setApiKeyEnc("enc1:not-a-valid-ciphertext");

        // 凭据坏了不能让解析路径整体炸成 500；按无凭据调用，调用侧会落到 index_error，
        // 用户点「测试连接」能看到确切原因
        assertNull(service.activeEndpoint(1L).orElseThrow().apiKey());
    }

    @Test
    void spiViewExposesTransportOverridesForCallers() {
        ModelEndpointEntity e = stored(1L, ModelEndpointEntity.PROVIDER_OPENAI, true,
                ModelEndpointEntity.STATUS_ACTIVE);
        e.setTopK(7);
        e.setThreshold(0.42);

        ModelEndpointView v = service.activeEndpoint(1L).orElseThrow();

        assertEquals(7, v.topK());
        assertEquals(0.42, v.threshold());
        assertEquals(30, v.timeoutSeconds());
        assertEquals(32, v.batchSize());
        assertFalse(v.mock());
    }

    // ---------------- CAP-55 决策端点（DECISION） ----------------

    @Test
    void decisionEndpointDefaultsToLayaProviderAndAcceptsEmptyModel() {
        // 向量语义字段带越界值也不报错——它们对决策端点没有意义，只当没传（与 CHAT 同口径）
        ModelEndpointApiView view = service.create(new ModelEndpointRequest("DECISION", "laya 边车",
                null, "http://127.0.0.1:8377", null, null, 5, 999, 0, 1.5, null));

        assertEquals(ModelEndpointEntity.KIND_DECISION, view.kind());
        assertEquals(ModelEndpointEntity.PROVIDER_LAYA, view.provider(), "provider 省略时按 kind 落 laya");
        assertNull(view.model(), "checkpoint 别名可空 = 由边车按语言自动路由");
        assertNull(view.topK(), "决策端点不吃检索参数");
        assertNull(view.threshold());
        assertEquals(32, view.batchSize(), "batchSize 列 NOT NULL：保留默认值但不使用");
        assertEquals(5, view.timeoutSeconds());
    }

    @Test
    void decisionEndpointKeepsCheckpointAliasAsModel() {
        ModelEndpointApiView view = service.create(new ModelEndpointRequest("DECISION", "laya 边车",
                "laya", "http://127.0.0.1:8377", "sk-gw", "multilingual", 5, null, null, null, null));

        assertEquals("multilingual", view.model(), "model 存的是 laya 的 checkpoint 别名，得原样带去边车");
        assertTrue(view.hasApiKey(), "边车常在网关后面，凭据字段仍可用");
    }

    @Test
    void decisionEndpointRequiresBaseUrl() {
        DevMindException ex = assertThrows(DevMindException.class, () -> service.create(
                new ModelEndpointRequest("DECISION", "laya 边车", "laya", null, null, null,
                        5, null, null, null, null)));

        assertTrue(ex.getMessage().contains("baseUrl"), ex.getMessage());
    }

    @Test
    void decisionEndpointAcceptsMockProviderForOfflineTests() {
        ModelEndpointApiView view = service.create(new ModelEndpointRequest("DECISION", "假决策",
                "mock", null, null, null, 5, null, null, null, null));

        assertEquals(ModelEndpointEntity.KIND_DECISION, view.kind());
        assertEquals(ModelEndpointEntity.PROVIDER_MOCK, view.provider());
    }

    @Test
    void providerMustMatchKind() {
        // EMBEDDING + laya 落库了必错；CAP-116 起 EMBEDDING 在 kind 白名单处就被拦下（一样不许进库）
        assertThrows(DevMindException.class, () -> service.create(new ModelEndpointRequest(
                "EMBEDDING", "向量", "laya", "http://127.0.0.1:8377", null, "bge-m3",
                5, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.create(new ModelEndpointRequest(
                "CHAT", "对话", "laya", "https://api.example.com/v1", null, "gpt-4o-mini",
                5, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.create(new ModelEndpointRequest(
                "DECISION", "决策", "openai-compatible", "http://127.0.0.1:8377", null, null,
                5, null, null, null, null)));
    }

    @Test
    void kindRejectionMessageNamesEveryOpenKind() {
        DevMindException ex = assertThrows(DevMindException.class, () -> service.create(
                new ModelEndpointRequest("RERANK", "重排", null, "https://api.example.com/v1", null,
                        "bge-reranker", 5, null, null, null, null)));

        assertTrue(ex.getMessage().contains("DECISION"), "白名单提示要跟着放开: " + ex.getMessage());
    }

    @Test
    void decisionDefaultIsTrackedSeparatelyFromOtherKinds() {
        stored(3L, ModelEndpointEntity.KIND_DECISION, ModelEndpointEntity.PROVIDER_LAYA, false,
                ModelEndpointEntity.STATUS_ACTIVE);

        service.setDefault(3L);

        verify(repo).clearDefaultExcept(eq(ModelEndpointEntity.KIND_DECISION), eq(3L), any(Instant.class));
    }
}
