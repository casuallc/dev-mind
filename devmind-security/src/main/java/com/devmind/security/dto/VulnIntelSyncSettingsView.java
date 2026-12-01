package com.devmind.security.dto;

import java.time.Instant;

/**
 * 漏洞情报同步设置视图（CAP-66 FR-10-6）。
 *
 * @param enabled        实际生效值 = {@code configEnabled && switchEnabled}；false 表示定时同步、
 *                       手动同步与按需补拉全部不再执行
 * @param configEnabled  配置文件 {@code devmind.security.intel-enabled} 的硬开关；false = 离线环境，
 *                       界面不允许开启（PUT enabled=true 返回 409）
 * @param switchEnabled  界面开关值（DB 落库；无配置行时默认 true）
 * @param updatedAt      最近一次界面调整时间（无配置行为 null）
 * @param updatedBy      最近一次界面调整操作人（无配置行为 null）
 */
public record VulnIntelSyncSettingsView(boolean enabled, boolean configEnabled, boolean switchEnabled,
                                        Instant updatedAt, String updatedBy) {
}
