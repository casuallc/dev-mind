package com.devmind.knowledge.service;

import com.devmind.task.api.AsyncTaskHandler;
import com.devmind.task.api.NonRetryableTaskException;
import com.devmind.task.api.TaskContext;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

/**
 * CAP-119 FR-12 分析任务的 devmind-task 处理器（type=knowledge.analysis）。
 *
 * <p>payload 固定 {@code {"runId": "..."}}；运行与步骤快照在登记事务提交后派发，
 * 执行细节见 {@link KnowledgeAnalysisExecutionService#executeRun}。</p>
 */
@Component
public class KnowledgeAnalysisTaskHandler implements AsyncTaskHandler {

    private final KnowledgeAnalysisExecutionService executionService;
    private final ObjectMapper mapper;

    public KnowledgeAnalysisTaskHandler(KnowledgeAnalysisExecutionService executionService,
                                        ObjectMapper mapper) {
        this.executionService = executionService;
        this.mapper = mapper;
    }

    @Override
    public String type() {
        return KnowledgeAnalysisExecutionService.TASK_TYPE;
    }

    @Override
    public String description() {
        return "知识分析运行（CAP-119）";
    }

    @Override
    public String payloadTemplate() {
        return "{\"runId\": \"\"}";
    }

    @Override
    public void execute(String payload, TaskContext ctx) {
        Map<String, Object> body;
        try {
            body = mapper.readValue(payload == null ? "" : payload, new TypeReference<>() {
            });
        } catch (RuntimeException e) {
            throw new NonRetryableTaskException("分析任务载荷非法: " + e.getMessage());
        }
        if (body.get("runId") instanceof String runId && !runId.isBlank()) {
            executionService.executeRun(runId, ctx);
            return;
        }
        throw new NonRetryableTaskException("分析任务载荷缺少 runId");
    }
}
