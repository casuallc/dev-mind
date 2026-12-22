package com.devmind.project.dto;

/**
 * CAP-62 FR-02 可见性切换请求/视图：PUBLIC / PRIVATE（WORKLOG 项目锁定 PRIVATE，不可改）。
 */
public record VisibilityRequest(String visibility) {
}
