package com.devmind.knowledge.plugin;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * CAP-119 FR-07 内置手工来源插件（manual/1）：文件上传与结构化表单经统一网关逐条提交，
 * 无远端可拉取——连接测试恒通过，预览提示手工语义，collect 不支持。
 */
@Component
public class ManualCollectionPlugin implements KnowledgeCollectionPlugin {

    @Override
    public String pluginId() {
        return "manual";
    }

    @Override
    public String version() {
        return "1";
    }

    @Override
    public boolean supportsCollect() {
        return false;
    }

    @Override
    public CollectionContracts.TestResult testConnection(Map<String, String> config) {
        return CollectionContracts.TestResult.ok("手工来源无需连接测试，直接通过统一网关提交");
    }

    @Override
    public CollectionContracts.PreviewResult preview(Map<String, String> config, int limit) {
        return new CollectionContracts.PreviewResult(List.of(), false,
                "手工来源由贡献者逐条提交，无自动采集范围可预览");
    }

    @Override
    public CollectionContracts.CollectResult collect(Map<String, String> config, String cursor, int maxItems) {
        throw new DevMindException(ErrorCode.BAD_REQUEST, "手工来源不支持拉取采集");
    }
}
