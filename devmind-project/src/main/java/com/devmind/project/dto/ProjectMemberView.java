package com.devmind.project.dto;

import java.time.Instant;

/**
 * CAP-62 FR-02 项目成员视图。username 即 users.username；displayName 供列表展示。
 */
public record ProjectMemberView(
        String username,
        String displayName,
        /** OWNER / MEMBER */
        String role,
        Instant createdAt,
        String createdBy) {
}
