package com.devmind.knowledge.plugin;

import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-07 采集插件 SPI：业务/渠道来源以 Spring bean 注册，来源实例钉住插件 ID+版本。
 *
 * <p>契约：
 * <ul>
 *   <li>{@code pluginId() + version()} 全局唯一——重复注册启动期 fail-fast；版本一经被启用实例
 *       引用不得移除（启动校验兜底）；</li>
 *   <li>传入 {@code config} 为已解密的明文键值；插件不得把配置写入日志（secret 脱敏由服务层负责，
 *       插件侧同样不得打印）；</li>
 *   <li>插件只负责「从来源取数」，登记一律经统一接收网关（服务层完成），插件不直写资料表；</li>
 *   <li>{@link #collect} 必须按来源稳定顺序返回条目并给每条目提供位置游标，服务层据此实现
 *       「游标仅推进到连续确认位置」。</li>
 * </ul>
 */
public interface KnowledgeCollectionPlugin {

    /** 插件 ID（来源实例引用，发布后禁改）。 */
    String pluginId();

    /** 插件版本（随实现升级递增；实例钉住具体版本）。 */
    String version();

    /** 配置定义；空 = 无需配置。secret 类型字段由服务层加密落库、调用前解密。 */
    default List<CollectionContracts.ConfigField> configSchema() {
        return List.of();
    }

    /** 是否支持拉取采集；false（如手工来源）时实例不可发起同步运行。 */
    default boolean supportsCollect() {
        return true;
    }

    /** 可原地修改的快照来源在新运行重扫，失败重试仍使用连续确认游标。 */
    default boolean rescanOnNewRun() {
        return false;
    }

    /** 连接测试：验证配置可达性与凭据有效性，不读取业务数据。 */
    CollectionContracts.TestResult testConnection(Map<String, String> config);

    /** 范围预览：返回按当前配置将采集的条目清单（不落库），limit 为本次预览上限。 */
    CollectionContracts.PreviewResult preview(Map<String, String> config, int limit);

    /**
     * 增量采集：从 {@code cursor}（可空 = 从头）起返回至多 {@code maxItems} 条。
     * 实现方需容忍被重复调用（服务层失败重试/游标重放）。
     */
    CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems);
}
