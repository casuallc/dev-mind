package com.devmind.auth.dto;

/**
 * CAP-62 FR-02 成员选择器用的轻量用户视图（已认证即可查，非 ADMIN 可用）：
 * 仅暴露 username/displayName，不含角色/状态等管理字段。
 */
public record UserLookupView(String username, String displayName) {
}
