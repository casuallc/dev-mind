package com.devmind.knowledge.dto;

import java.time.Instant;

/**
 * 知识库视图（CAP-44 FR-01）。CAP-94 起知识库去项目化：不再输出 scope/projectId/projectName。
 * CAP-116 起去向量化：不再输出向量端点绑定与血缘失配信息。
 *
 * @param id          库 ID
 * @param name        名称
 * @param description 描述
 * @param status      active | archived
 * @param entryCount  条目数
 * @param chunkCount  分块数
 * @param indexStats  索引健康度
 * @param createdAt   创建时间
 * @param updatedAt   更新时间
 */
public record KnowledgeBaseView(
        Long id,
        String name,
        String description,
        String status,
        long entryCount,
        long chunkCount,
        IndexStats indexStats,
        Instant createdAt,
        Instant updatedAt) {

    /** 索引健康度：条目的索引状态分布（pending 含 CAP-116 前存量 disabled 待重排条目）。 */
    public record IndexStats(long ready, long pending, long failed) {
    }
}
