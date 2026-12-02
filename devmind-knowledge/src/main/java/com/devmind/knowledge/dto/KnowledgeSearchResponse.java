package com.devmind.knowledge.dto;

import com.devmind.common.knowledge.KnowledgeRetriever;
import java.util.List;

/**
 * CAP-44 FR-06 检索请求/响应（POST /api/knowledge/search，前端检索测试页用）。
 *
 * @param degradedReason 降级原因（CAP-116 起收敛两态）：NONE | INDEX_EMPTY
 */
public record KnowledgeSearchResponse(List<KnowledgeRetriever.RetrievedChunk> chunks,
                                      KnowledgeRetriever.DegradedReason degradedReason) {

    /** 检索请求。kbIds 目标库集合；topK 空/<=0 取配置默认。 */
    public record KnowledgeSearchRequest(List<Long> kbIds, String query, Integer topK) {
    }
}
