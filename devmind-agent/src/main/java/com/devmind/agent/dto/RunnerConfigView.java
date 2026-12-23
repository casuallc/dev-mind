package com.devmind.agent.dto;

import java.util.List;

/**
 * CAP-126 Agent 节点 runner.json 配置建议稿与全字段说明（GET /api/agent-nodes/{id}/runner-config）。
 * config 是平台按当前入口与目标 OS 生成的完整建议稿，不是节点上正在运行的实际文件。
 */
public record RunnerConfigView(Long nodeId, String nodeName, String os, String fileName, String serverUrl,
                               String config, List<String> notes, List<RunnerConfigFieldView> fields) {
}
