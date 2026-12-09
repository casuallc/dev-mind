package com.devmind.knowledge.service;

import com.devmind.task.api.AsyncTaskHandler;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * CAP-119 FR-19 批量分析任务的 devmind-task 处理器（type=knowledge.analysis.batch）。
 *
 * <p>payload 固定 {@code {"batchId": "..."}}；批次与条目在登记事务提交后派发，
 * 执行细节见 {@link KnowledgeAnalysisBatchService#executeBatch}。</p>
 */
@Component
public class KnowledgeAnalysisBatchTaskHandler implements AsyncTaskHandler {

    private final KnowledgeAnalysisBatchService batchService;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisBatchTaskHandler(KnowledgeAnalysisBatchService batchService,
                                             ObjectMapper mapper) {
        this.batchService = batchService;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return KnowledgeAnalysisBatchService.TASK_TYPE;
    }

    @Override
    public String description() {
        return "知识批量分析任务（CAP-119）";
    }

    @Override
    public String payloadTemplate() {
        return "{\"batchId\": \"\"}";
    }

    @Override
    public void execute(String payload, TaskContext ctx) {
        Map<String, Object> body;
        try {
            body = mapper.readValue(payload == null ? "" : payload, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new NonRetryableTaskException("批量分析任务载荷非法: " + e.getMessage());
        }
        if (body.get("batchId") instanceof String batchId && !batchId.isBlank()) {
            batchService.executeBatch(batchId, ctx);
            return;
        }
        throw new NonRetryableTaskException("批量分析任务载荷缺少 batchId");
    }
}
