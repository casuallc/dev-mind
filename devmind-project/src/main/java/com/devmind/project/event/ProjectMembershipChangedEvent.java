package com.devmind.project.event;

import com.devmind.common.event.TargetedNotificationEvent;

import java.time.Instant;

/**
 * CAP-62 FR-02 项目成员变更事件：经事件总线发定向站内信给当事人（TargetedNotificationEvent），
 * 不打扰全站。entityId 带接收人后缀，配合通知去重窗口按人独立。
 */
public record ProjectMembershipChangedEvent(
        String projectId,
        String projectName,
        /** 受影响用户（通知接收人） */
        String affectedUser,
        /** ADDED / REMOVED / ROLE_CHANGED / OWNER_TRANSFERRED */
        String changeType,
        /** 新项目角色（REMOVED 时为 null） */
        String newRole,
        String operator,
        Instant occurredAt) implements TargetedNotificationEvent {

    @Override
    public String type() {
        return "project.membership.changed";
    }

    @Override
    public String recipient() {
        return affectedUser;
    }

    @Override
    public String level() {
        return "P1";
    }

    @Override
    public String title() {
        return switch (changeType) {
            case "ADDED" -> "你已加入项目「" + projectName + "」";
            case "REMOVED" -> "你已被移出项目「" + projectName + "」";
            case "OWNER_TRANSFERRED" -> "你已成为项目「" + projectName + "」的负责人";
            default -> "项目「" + projectName + "」成员变更";
        };
    }

    @Override
    public String body() {
        String roleText = "OWNER".equals(newRole) ? "负责人" : "成员";
        return switch (changeType) {
            case "ADDED" -> operator + " 将你加入项目，角色：" + roleText;
            case "REMOVED" -> operator + " 将你移出项目，项目内容对你不再可见";
            case "OWNER_TRANSFERRED" -> operator + " 将项目负责人转让给你，原负责人转为普通成员";
            default -> operator + " 更新了你在项目中的角色：" + roleText;
        };
    }

    @Override
    public String entityType() {
        return "PROJECT";
    }

    @Override
    public String entityId() {
        return projectId + ":" + affectedUser;
    }
}
