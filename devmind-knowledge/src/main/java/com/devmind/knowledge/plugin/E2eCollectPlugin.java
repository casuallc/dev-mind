package com.devmind.knowledge.plugin;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * CAP-119 M1 E2E 专用采集插件（仅 e2e profile 注册）：配置驱动条目、游标=下标，
 * 用于无真实业务系统时验证来源实例管理/同步运行/游标推进/失败重试全链路。
 *
 * <p>配置项：
 * <ul>
 *   <li>{@code itemsJson}——JSON 数组，每项 {recordId, revision, title, content, tags?}，
 *       游标按下标推进（"0","1",…）；</li>
 *   <li>{@code failConnect}——"true" 时 testConnection 失败（模拟凭据失效）；</li>
 *   <li>{@code failRecordId}——collect 时该记录的标题置空（触发接收 400 → 运行 PARTIAL）；</li>
 *   <li>{@code failCollect}——"true" 时 collect 整体抛错（运行 FAILED，游标不动）；</li>
 *   <li>{@code token}/{@code expectToken}——SECRET 凭据与期望值，断言解密链路到达插件。</li>
 * </ul>
 */
@Component
@Profile("e2e")
public class E2eCollectPlugin implements KnowledgeCollectionPlugin {

    private final ObjectMapper mapper;

    public E2eCollectPlugin(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public String pluginId() {
        return "e2e-collect";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public List<CollectionContracts.ConfigField> configSchema() {
        return List.of(
                CollectionContracts.ConfigField.text("itemsJson", "条目清单 JSON", true),
                CollectionContracts.ConfigField.secret("token", "访问凭据（验证加密/脱敏链路）", false),
                CollectionContracts.ConfigField.string("failConnect", "模拟连接失败(true)", false),
                CollectionContracts.ConfigField.string("failRecordId", "模拟条目失败 recordId", false),
                CollectionContracts.ConfigField.string("failCollect", "模拟整体拉取失败(true)", false),
                CollectionContracts.ConfigField.string("expectToken", "断言解密凭据等于该值", false));
    }

    @Override
    public CollectionContracts.TestResult testConnection(Map<String, String> config) {
        if (truthy(config.get("failConnect"))) {
            return CollectionContracts.TestResult.fail("模拟连接失败（failConnect=true）");
        }
        String tokenError = checkToken(config);
        if (tokenError != null) {
            return CollectionContracts.TestResult.fail(tokenError);
        }
        return CollectionContracts.TestResult.ok("连接成功，条目数 " + parseItems(config).size());
    }

    @Override
    public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
        List<CollectionContracts.PreviewItem> items = parseItems(config).stream()
                .limit(Math.max(limit, 1))
                .map(item -> new CollectionContracts.PreviewItem(
                        str(item.get("recordId")), str(item.get("revision")),
                        str(item.get("title")), "MD", null))
                .toList();
        return new CollectionContracts.PreviewResult(items, false, null);
    }

    @Override
    public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
        if (truthy(config.get("failCollect"))) {
            throw new DevMindException(ErrorCode.INTERNAL, "模拟整体拉取失败（failCollect=true）");
        }
        String tokenError = checkToken(config);
        if (tokenError != null) {
            throw new DevMindException(ErrorCode.INTERNAL, tokenError);
        }
        String failRecordId = config.get("failRecordId");
        List<Map<String, Object>> all = parseItems(config);
        int from = 0;
        if (cursor != null && !cursor.isBlank()) {
            try {
                from = Integer.parseInt(cursor.trim()) + 1;
            } catch (NumberFormatException e) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "E2E 插件游标必须是下标: " + cursor);
            }
        }
        int size = maxItems <= 0 ? 100 : maxItems;
        List<CollectionContracts.CollectItem> batch = new ArrayList<>();
        int end = Math.min(all.size(), from + size);
        for (int i = from; i < end; i++) {
            Map<String, Object> raw = all.get(i);
            String recordId = str(raw.get("recordId"));
            // 命中 failRecordId 的条目标题置空 → 接收网关 400 → 该条 FAILED（游标在此产生缺口）
            String title = recordId != null && recordId.equals(failRecordId) ? " " : str(raw.get("title"));
            batch.add(new CollectionContracts.CollectItem(recordId, str(raw.get("revision")), title,
                    "MD", str(raw.get("content")), null, null, null,
                    null, null, null, List.of(), List.of(), List.of(), null, String.valueOf(i)));
        }
        return new CollectionContracts.CollectResult(batch, end < all.size());
    }

    /** 配置了 expectToken 时断言解密后的 token 与之相等——验证凭据加密→解密链路到达插件。 */
    private static String checkToken(Map<String, String> config) {
        String expect = config.get("expectToken");
        if (expect == null || expect.isBlank()) {
            return null;
        }
        return expect.equals(config.get("token")) ? null : "解密凭据与 expectToken 不符（加密链路异常）";
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> parseItems(Map<String, String> config) {
        String json = config.get("itemsJson");
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return mapper.readValue(json, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "itemsJson 非法: " + e.getMessage());
        }
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }

    private static boolean truthy(String value) {
        return "true".equalsIgnoreCase(value);
    }
}
