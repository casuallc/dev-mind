package com.devmind.knowledge.dto;

import java.util.List;
import java.util.Map;

/** CAP-119 FR-07 来源实例管理请求 DTO（Jackson 3：布尔一律包装类型）。 */
public final class KnowledgeSourceCommands {

    private KnowledgeSourceCommands() {
    }

    /**
     * 创建/更新来源实例。创建时 pluginId/sourceKey 必填；更新时这两字段忽略（身份不可变）。
     * config 只接受插件 config-schema 声明的键；secret 字段传掩码或空 = 保留已存密文。
     * cursorPolicy：配置或分类映射变化时必填，KEEP 保留游标 / RESET 清空重采。
     */
    public record SourceUpsertRequest(String pluginId, String pluginVersion, String sourceKey,
                                      String name, String status, String triggerMode,
                                      String maintainer, String defaultAccessMode,
                                      String defaultSensitivity, String projectId,
                                      MappingRequest mapping, Map<String, String> config,
                                      String cursorPolicy) {
    }

    /** 来源级分类映射：采集条目未带分类时按 valueSource 套用。 */
    public record MappingRequest(List<String> businessDomains, List<String> contentTypes,
                                 String valueSource) {
    }

    /** 显式游标调整（reason 必填，写审计）。cursor 为空串 = 清空重采。 */
    public record CursorUpdateRequest(String cursor, String reason) {
    }
}
