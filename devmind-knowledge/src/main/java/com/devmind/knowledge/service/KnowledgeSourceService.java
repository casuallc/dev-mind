package com.devmind.knowledge.service;

import com.devmind.auth.IdentityService;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.config.KnowledgeCipher;
import com.devmind.knowledge.config.KnowledgeProperties;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.CursorUpdateRequest;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.MappingRequest;
import com.devmind.knowledge.dto.KnowledgeSourceCommands.SourceUpsertRequest;
import com.devmind.knowledge.dto.KnowledgeViews.SourceInstanceView;
import com.devmind.knowledge.dto.KnowledgeViews.SourcePreviewItemView;
import com.devmind.knowledge.dto.KnowledgeViews.SourcePreviewView;
import com.devmind.knowledge.dto.KnowledgeViews.SourceTestView;
import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.plugin.CollectionContracts;
import com.devmind.knowledge.plugin.KnowledgeCollectionPlugin;
import com.devmind.knowledge.plugin.KnowledgePluginRegistry;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeMaterialRepository;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CAP-119 FR-07 来源实例管理：CRUD、连接测试、范围预览、凭据加密与显式游标处理。
 *
 * <p>凭据：插件 config-schema 中 SECRET 字段加密落库（enc1: 密文），视图只回掩码；
 * 更新时掩码/空值 = 保留已存密文。配置与分类映射属「身份或范围」语义——发生变化时
 * 必须显式给出 cursorPolicy（KEEP/RESET），不允许静默保留游标。</p>
 */
@Service
public class KnowledgeSourceService {

    /** secret 字段视图掩码；更新时收到该值按「未修改」处理。 */
    public static final String SECRET_MASK = "******";

    private static final Set<String> TRIGGER_MODES = Set.of(
            KnowledgeSourceInstanceEntity.TRIGGER_MANUAL, KnowledgeSourceInstanceEntity.TRIGGER_SCHEDULED);
    private static final Set<String> VALUE_SOURCES = Set.of(
            KnowledgeRevisionDomainEntity.SOURCE_ORIGINAL,
            KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED,
            KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED);

    private final KnowledgeSourceInstanceRepository sources;
    private final KnowledgeMaterialRepository materials;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgePluginRegistry registry;
    private final KnowledgeCipher cipher;
    private final KnowledgeProperties props;
    private final KnowledgeAuditService audit;
    private final IdentityService identityService;
    private final ObjectMapper mapper;

    public KnowledgeSourceService(KnowledgeSourceInstanceRepository sources,
                                  KnowledgeMaterialRepository materials,
                                  KnowledgeBusinessDomainRepository domains,
                                  KnowledgeContentTypeRepository contentTypes,
                                  KnowledgePluginRegistry registry,
                                  KnowledgeCipher cipher,
                                  KnowledgeProperties props,
                                  KnowledgeAuditService audit,
                                  IdentityService identityService,
                                  ObjectMapper mapper) {
        this.sources = sources;
        this.materials = materials;
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.registry = registry;
        this.cipher = cipher;
        this.props = props;
        this.audit = audit;
        this.identityService = identityService;
        this.mapper = mapper;
    }

    // ---------------- 查询 ----------------

    public List<SourceInstanceView> list() {
        return sources.findAll().stream().map(this::toView).toList();
    }

    public SourceInstanceView get(String id) {
        return toView(requireInstance(id));
    }

    public KnowledgeSourceInstanceEntity requireInstance(String id) {
        return sources.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "来源实例不存在: " + id));
    }

    public KnowledgeCollectionPlugin requirePlugin(KnowledgeSourceInstanceEntity instance) {
        return registry.find(instance.getPluginId(), instance.getPluginVersion())
                .orElseThrow(() -> new DevMindException(ErrorCode.CONFLICT,
                        "来源实例引用的插件版本未注册: " + instance.getPluginId() + "@"
                                + instance.getPluginVersion() + "（请停用实例或恢复插件）"));
    }

    /** 解密后的配置明文（供 test/preview/collect 调用插件；禁止打印日志）。 */
    public Map<String, String> decryptedConfig(KnowledgeSourceInstanceEntity instance) {
        Map<String, String> config = readConfig(instance.getConfigJson());
        KnowledgeCollectionPlugin plugin = requirePlugin(instance);
        Map<String, String> decrypted = new LinkedHashMap<>(config);
        for (CollectionContracts.ConfigField field : plugin.configSchema()) {
            if ("SECRET".equals(field.type())) {
                String value = decrypted.get(field.key());
                if (value != null && !value.isEmpty()) {
                    decrypted.put(field.key(), cipher.decrypt(value));
                }
            }
        }
        return decrypted;
    }

    // ---------------- 创建 / 更新 / 删除 ----------------

    public SourceInstanceView create(SourceUpsertRequest req) {
        if (req == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "请求不能为空");
        }
        String pluginId = required(req.pluginId(), "pluginId", 64);
        String sourceKey = required(req.sourceKey(), "sourceKey", 128);
        KnowledgeCollectionPlugin plugin = resolvePluginForCreate(pluginId, req.pluginVersion());
        if (sources.findByPluginIdAndSourceKey(pluginId, sourceKey).isPresent()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "同一插件下来源标识已存在: " + pluginId + "/" + sourceKey);
        }
        KnowledgeSourceInstanceEntity instance = new KnowledgeSourceInstanceEntity();
        instance.setId(KnowledgeIds.of("src"));
        instance.setPluginId(plugin.pluginId());
        instance.setPluginVersion(plugin.version());
        instance.setSourceKey(sourceKey);
        instance.setConfigVersion(1);
        applyEditable(instance, req, true, writeMapping(req.mapping()));
        instance.setConfigJson(writeConfig(validateAndEncryptConfig(plugin, req.config(), Map.of())));
        instance.setCreatedAt(Instant.now());
        instance.setUpdatedAt(Instant.now());
        sources.save(instance);
        audit.record(actor(), "source", instance.getId(), "SOURCE_CREATE", true,
                plugin.pluginId() + "@" + plugin.version() + "/" + sourceKey);
        return toView(instance);
    }

    public SourceInstanceView update(String id, SourceUpsertRequest req) {
        if (req == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "请求不能为空");
        }
        KnowledgeSourceInstanceEntity instance = requireInstance(id);
        if (KnowledgeSourceInstanceEntity.MANUAL_ID.equals(id)
                && req.status() != null
                && KnowledgeSourceInstanceEntity.STATUS_DISABLED.equals(req.status().trim().toUpperCase(Locale.ROOT))) {
            throw new DevMindException(ErrorCode.CONFLICT, "内置手工来源不可停用");
        }
        KnowledgeCollectionPlugin plugin = requirePlugin(instance);
        String oldConfig = instance.getConfigJson() == null ? "{}" : instance.getConfigJson();
        String oldMapping = instance.getMappingJson() == null ? "" : instance.getMappingJson();

        // 先算后改：游标策略校验失败时不得污染实体（config=null 表示不触碰配置；显式 {} 才是全量重置）
        Map<String, String> merged = req.config() == null
                ? readConfig(oldConfig)
                : validateAndEncryptConfig(plugin, req.config(), readConfig(oldConfig));
        String newConfig = writeConfig(merged);
        String newMapping = writeMapping(req.mapping());
        boolean scopeChanged = !semanticEquals(oldConfig, newConfig)
                || !oldMapping.equals(newMapping == null ? "" : newMapping);
        String policy = req.cursorPolicy() == null ? "" : req.cursorPolicy().trim().toUpperCase(Locale.ROOT);
        if (scopeChanged && !"KEEP".equals(policy) && !"RESET".equals(policy)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "配置或分类映射发生变化，必须显式指定 cursorPolicy=KEEP（保留游标）或 RESET（清空重采）");
        }

        applyEditable(instance, req, false, newMapping);
        instance.setConfigJson(newConfig);
        if (scopeChanged) {
            instance.setConfigVersion(instance.getConfigVersion() + 1);
            if ("RESET".equals(policy)) {
                instance.setSyncCursor(null);
            }
        }
        instance.setUpdatedAt(Instant.now());
        sources.save(instance);
        audit.record(actor(), "source", id, "SOURCE_UPDATE", true,
                scopeChanged ? "scopeChanged, cursorPolicy=" + req.cursorPolicy() : "no scope change");
        return toView(instance);
    }

    public void delete(String id) {
        if (KnowledgeSourceInstanceEntity.MANUAL_ID.equals(id)) {
            throw new DevMindException(ErrorCode.CONFLICT, "内置手工来源不可删除");
        }
        KnowledgeSourceInstanceEntity instance = requireInstance(id);
        long materialCount = materials.countBySourceInstanceId(id);
        if (materialCount > 0) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "来源实例下已有 " + materialCount + " 份资料，不可删除；请改用停用");
        }
        sources.delete(instance);
        audit.record(actor(), "source", id, "SOURCE_DELETE", true,
                instance.getPluginId() + "/" + instance.getSourceKey());
    }

    // ---------------- 连接测试 / 范围预览 / 游标 ----------------

    public SourceTestView test(String id) {
        KnowledgeSourceInstanceEntity instance = requireInstance(id);
        KnowledgeCollectionPlugin plugin = requirePlugin(instance);
        CollectionContracts.TestResult result;
        try {
            result = plugin.testConnection(decryptedConfig(instance));
        } catch (DevMindException e) {
            result = CollectionContracts.TestResult.fail(e.getMessage());
        } catch (RuntimeException e) {
            result = CollectionContracts.TestResult.fail("连接测试异常: " + e.getMessage());
        }
        audit.record(actor(), "source", id, "SOURCE_TEST", result.ok(), result.message());
        return new SourceTestView(result.ok(), result.message());
    }

    public SourcePreviewView preview(String id, Integer limit) {
        KnowledgeSourceInstanceEntity instance = requireInstance(id);
        KnowledgeCollectionPlugin plugin = requirePlugin(instance);
        int max = limit == null || limit <= 0 ? props.getPreviewLimit()
                : Math.min(limit, props.getPreviewLimit());
        CollectionContracts.PreviewResult result;
        try {
            result = plugin.preview(decryptedConfig(instance), max);
        } catch (DevMindException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "范围预览失败: " + e.getMessage(), e);
        }
        List<SourcePreviewItemView> items = result.items() == null ? List.of()
                : result.items().stream()
                        .map(i -> new SourcePreviewItemView(i.sourceRecordId(), i.sourceRevision(),
                                i.title(), i.format(), i.sourceUpdatedAt()))
                        .toList();
        audit.record(actor(), "source", id, "SOURCE_PREVIEW", true, "items=" + items.size());
        return new SourcePreviewView(items, result.limited(), result.message());
    }

    public SourceInstanceView updateCursor(String id, CursorUpdateRequest req) {
        if (req == null || req.reason() == null || req.reason().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "游标调整必须填写原因（reason）");
        }
        KnowledgeSourceInstanceEntity instance = requireInstance(id);
        String cursor = req.cursor() == null || req.cursor().isBlank() ? null : req.cursor().trim();
        if (cursor != null && cursor.length() > 1000) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "游标超过 1000 字符上限");
        }
        String before = instance.getSyncCursor();
        instance.setSyncCursor(cursor);
        instance.setUpdatedAt(Instant.now());
        sources.save(instance);
        audit.record(actor(), "source", id, "SOURCE_CURSOR", true,
                "from=" + before + " to=" + cursor + " reason=" + req.reason().trim());
        return toView(instance);
    }

    // ---------------- 内部装配 ----------------

    private void applyEditable(KnowledgeSourceInstanceEntity instance, SourceUpsertRequest req,
                               boolean create, String mappingJson) {
        instance.setName(required(req.name(), "name", 200));
        String status = req.status() == null || req.status().isBlank()
                ? KnowledgeSourceInstanceEntity.STATUS_ACTIVE
                : req.status().trim().toUpperCase(Locale.ROOT);
        if (!KnowledgeSourceInstanceEntity.STATUS_ACTIVE.equals(status)
                && !KnowledgeSourceInstanceEntity.STATUS_DISABLED.equals(status)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "status 仅支持 ACTIVE/DISABLED");
        }
        instance.setStatus(status);
        String triggerMode = req.triggerMode() == null || req.triggerMode().isBlank()
                ? KnowledgeSourceInstanceEntity.TRIGGER_MANUAL
                : req.triggerMode().trim().toUpperCase(Locale.ROOT);
        if (!TRIGGER_MODES.contains(triggerMode)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "triggerMode 仅支持 MANUAL/SCHEDULED");
        }
        instance.setTriggerMode(triggerMode);
        instance.setMaintainer(req.maintainer() == null || req.maintainer().isBlank()
                ? actor() : req.maintainer().trim());

        String accessMode = req.defaultAccessMode() == null || req.defaultAccessMode().isBlank()
                ? null : req.defaultAccessMode().trim().toUpperCase(Locale.ROOT);
        if (accessMode != null
                && !KnowledgeMaterialEntity.ACCESS_PRIVATE.equals(accessMode)
                && !KnowledgeMaterialEntity.ACCESS_PROJECT.equals(accessMode)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "defaultAccessMode 仅支持 PRIVATE/PROJECT");
        }
        String projectId = req.projectId() == null || req.projectId().isBlank() ? null : req.projectId().trim();
        if (KnowledgeMaterialEntity.ACCESS_PROJECT.equals(accessMode) && projectId == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "项目范围来源必须提供 projectId");
        }
        instance.setDefaultAccessMode(accessMode);
        instance.setProjectId(KnowledgeMaterialEntity.ACCESS_PROJECT.equals(accessMode) ? projectId : null);

        String sensitivity = req.defaultSensitivity() == null || req.defaultSensitivity().isBlank()
                ? null : req.defaultSensitivity().trim().toUpperCase(Locale.ROOT);
        if (sensitivity != null && !Set.of("NORMAL", "INTERNAL", "CONFIDENTIAL", "RESTRICTED").contains(sensitivity)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "defaultSensitivity 仅支持 NORMAL/INTERNAL/CONFIDENTIAL/RESTRICTED");
        }
        instance.setDefaultSensitivity(sensitivity);
        instance.setMappingJson(mappingJson);
    }

    private KnowledgeCollectionPlugin resolvePluginForCreate(String pluginId, String pluginVersion) {
        if (pluginVersion != null && !pluginVersion.isBlank()) {
            return registry.find(pluginId, pluginVersion.trim())
                    .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                            "采集插件版本不存在: " + pluginId + "@" + pluginVersion));
        }
        return registry.findLatest(pluginId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "采集插件不存在: " + pluginId));
    }

    /**
     * 校验并加密配置：键必须在插件 config-schema 内；必填校验；SECRET 字段加密落库，
     * 传入掩码/空值时保留已有密文。
     */
    private Map<String, String> validateAndEncryptConfig(KnowledgeCollectionPlugin plugin,
                                                         Map<String, String> incoming,
                                                         Map<String, String> existing) {
        Map<String, CollectionContracts.ConfigField> schema = new LinkedHashMap<>();
        for (CollectionContracts.ConfigField field : plugin.configSchema()) {
            schema.put(field.key(), field);
        }
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, String> provided = incoming == null ? Map.of() : incoming;
        for (Map.Entry<String, String> entry : provided.entrySet()) {
            String key = entry.getKey();
            CollectionContracts.ConfigField field = schema.get(key);
            if (field == null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "配置键不在插件定义内: " + key + "（插件 " + plugin.pluginId() + "）");
            }
            String value = entry.getValue();
            if ("SECRET".equals(field.type())) {
                if (value == null || value.isEmpty() || SECRET_MASK.equals(value)) {
                    String kept = existing.get(key);
                    if (kept != null && !kept.isEmpty()) {
                        result.put(key, kept);
                    }
                    continue;
                }
                result.put(key, cipher.isEncrypted(value) ? value : cipher.encrypt(value));
            } else if (value != null) {
                result.put(key, value);
            }
        }
        for (CollectionContracts.ConfigField field : schema.values()) {
            if (field.required()) {
                String value = result.get(field.key());
                if ((value == null || value.isBlank())
                        && (field.defaultValue() == null || field.defaultValue().isBlank())) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "必填配置缺失: " + field.key() + "（" + field.label() + "）");
                }
            }
            if ((result.get(field.key()) == null || result.get(field.key()).isBlank())
                    && field.defaultValue() != null && !field.defaultValue().isBlank()) {
                result.put(field.key(), field.defaultValue());
            }
        }
        return result;
    }

    private String writeMapping(MappingRequest mapping) {
        if (mapping == null) {
            return null;
        }
        List<String> domainCodes = validCodes(mapping.businessDomains(), true);
        List<String> typeCodes = validCodes(mapping.contentTypes(), false);
        String valueSource = mapping.valueSource() == null || mapping.valueSource().isBlank()
                ? KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED
                : mapping.valueSource().trim().toUpperCase(Locale.ROOT);
        if (!VALUE_SOURCES.contains(valueSource)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "mapping.valueSource 仅支持 ORIGINAL/SUGGESTED/CONFIRMED");
        }
        if (domainCodes.isEmpty() && typeCodes.isEmpty()) {
            return null;
        }
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("businessDomains", domainCodes);
        json.put("contentTypes", typeCodes);
        json.put("valueSource", valueSource);
        return mapper.writeValueAsString(json);
    }

    private List<String> validCodes(List<String> codes, boolean businessDomain) {
        if (codes == null || codes.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String raw : codes) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String code = raw.trim().toUpperCase(Locale.ROOT);
            if (!unique.add(code)) {
                continue;
            }
            boolean exists = businessDomain
                    ? domains.findById(code).map(d -> KnowledgeBusinessDomainEntity.STATUS_ACTIVE.equals(d.getStatus())).orElse(false)
                    : contentTypes.findById(code).map(c -> KnowledgeContentTypeEntity.STATUS_ACTIVE.equals(c.getStatus())).orElse(false);
            if (!exists) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        (businessDomain ? "业务领域" : "知识内容类型") + "编码不存在或已停用: " + code);
            }
        }
        return List.copyOf(unique);
    }

    // ---------------- 视图与 JSON ----------------

    private SourceInstanceView toView(KnowledgeSourceInstanceEntity instance) {
        Map<String, String> config = readConfig(instance.getConfigJson());
        boolean hasSecrets = false;
        KnowledgeCollectionPlugin plugin = registry
                .find(instance.getPluginId(), instance.getPluginVersion()).orElse(null);
        if (plugin != null) {
            for (CollectionContracts.ConfigField field : plugin.configSchema()) {
                if (!"SECRET".equals(field.type())) {
                    continue;
                }
                String value = config.get(field.key());
                if (value != null && !value.isEmpty()) {
                    config.put(field.key(), SECRET_MASK);
                    hasSecrets = true;
                }
            }
        }
        return new SourceInstanceView(instance.getId(), instance.getPluginId(),
                instance.getPluginVersion(), instance.getSourceKey(), instance.getName(),
                instance.getStatus(), instance.getTriggerMode(), instance.getMaintainer(),
                instance.getConfigVersion(), instance.getSyncCursor(),
                instance.getDefaultAccessMode(), instance.getDefaultSensitivity(),
                instance.getProjectId(), instance.getMappingJson(),
                writeConfig(config), hasSecrets, instance.getCreatedAt(), instance.getUpdatedAt());
    }

    private Map<String, String> readConfig(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, String> map = mapper.readValue(configJson, new TypeReference<>() {
            });
            return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "来源配置 JSON 损坏: " + e.getMessage(), e);
        }
    }

    private String writeConfig(Map<String, String> config) {
        try {
            return mapper.writeValueAsString(config == null ? Map.of() : config);
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "来源配置序列化失败: " + e.getMessage(), e);
        }
    }

    /** 语义比较：忽略键序差异（密文每次加密随机化，需先按明文语义解密比对）。 */
    private boolean semanticEquals(String oldJson, String newJson) {
        return decryptAll(readConfig(oldJson)).equals(decryptAll(readConfig(newJson)));
    }

    private Map<String, String> decryptAll(Map<String, String> config) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : config.entrySet()) {
            String value = entry.getValue();
            result.put(entry.getKey(), cipher.isEncrypted(value) ? cipher.decrypt(value) : value);
        }
        return result;
    }

    private String actor() {
        return identityService.currentActor();
    }

    private static String required(String value, String field, int max) {
        if (value == null || value.isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, field + " 不能为空");
        }
        String v = value.trim();
        if (v.length() > max) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, field + " 超过 " + max + " 字符上限");
        }
        return v;
    }
}
