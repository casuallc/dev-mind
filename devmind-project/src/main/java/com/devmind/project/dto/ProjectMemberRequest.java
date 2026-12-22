package com.devmind.project.dto;

/**
 * CAP-62 FR-02 成员管理请求：新增/变更角色共用。
 * role 仅接受 MEMBER（缺省 MEMBER）；OWNER 变更走 transfer-owner 端点。
 */
public record ProjectMemberRequest(String username, String role) {
}
