package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeSourceRunEntity;
import com.devmind.task.api.AsyncTaskHandler;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * CAP-119 FR-07 知识来源同步的 devmind-task 处理器（type=knowledge.sync）。
 *
 * <p>payload 两形态：手动/重试运行登记后提交 {@code {"runId": "..."}}；
 * 周期任务（管理页手工建/后续调度）只带 {@code {"sourceInstanceId": "..."}}，由本 handler 登记并内联执行。</p>
 */
@Component
public class KnowledgeSyncTaskHandler implements AsyncTaskHandler {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeSyncTaskHandler.class);

    private final KnowledgeSourceSyncService syncService;
    private final ObjectMapper mapper;

    public KnowledgeSyncTaskHandler(KnowledgeSourceSyncService syncService, ObjectMapper mapper) {
        this.syncService = syncService;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return KnowledgeSourceSyncService.TASK_TYPE;
    }

    @Override
    public String description() {
        return "知识来源同步运行（CAP-119）";
    }

    @Override
    public String payloadTemplate() {
        return "{\"sourceInstanceId\": \"\"}";
    }

    @Override
    public void execute(String payload, TaskContext ctx) {
        Map<String, Object> body;
        try {
            body = mapper.readValue(payload == null ? "" : payload, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new NonRetryableTaskException("同步任务载荷非法: " + e.getMessage());
        }
        Object runId = body.get("runId");
        Object sourceId = body.get("sourceInstanceId");
        if (runId instanceof String id && !id.isBlank()) {
            syncService.executeRun(id, ctx);
            return;
        }
        if (sourceId instanceof String id && !id.isBlank()) {
            log.info("知识来源周期同步触发: sourceInstanceId={}", id);
            syncService.runScheduled(id, ctx);
            return;
        }
        throw new NonRetryableTaskException("同步任务载荷缺少 runId / sourceInstanceId");
    }
}
