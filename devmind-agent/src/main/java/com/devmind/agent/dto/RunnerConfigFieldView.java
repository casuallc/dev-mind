package com.devmind.agent.dto;

/**
 * CAP-126 runner.json 单字段说明（查看/生成配置时随同展示）。
 * generatedValue 为本次生成文本中该字段的 JSON 片段；若该字段未写入 config，则为原因说明。
 */
public record RunnerConfigFieldView(String name, String type, boolean required, String defaultValue,
                                    String generatedValue, String description, String howToFill,
                                    String example) {
}
