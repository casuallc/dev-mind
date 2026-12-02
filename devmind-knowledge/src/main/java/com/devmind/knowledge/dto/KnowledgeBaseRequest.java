package com.devmind.knowledge.dto;

/**
 * 知识库创建/更新请求（CAP-44 FR-01）。CAP-94 起知识库去项目化：不再有 scope/projectId
 * （旧客户端传了由 Jackson 忽略，不报错）。CAP-116 起去向量化：不再有 modelEndpointId
 * （同理，旧客户端传了忽略）。
 *
 * @param name        名称（创建必填）
 * @param description 描述
 * @param status      active | archived
 */
public record KnowledgeBaseRequest(
        String name,
        String description,
        String status) {
}
