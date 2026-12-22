package com.devmind.common.event;

/**
 * 定向通知事件（CAP-62 FR-04）：业务模块发布，通知中心路由为仅接收人可见的站内信
 * （notifications.recipient = recipient()）。与 {@link SimpleDomainEvent} 的广播语义互补——
 * 成员变更等只与当事人相关的事件走本接口，避免打扰全站。
 */
public interface TargetedNotificationEvent extends DomainEvent {

    /** 接收人用户名（users.username / notifications.recipient）。 */
    String recipient();

    String title();

    String body();

    /** 分级 P0/P1/P2，默认 P2。 */
    default String level() {
        return "P2";
    }

    /** 关联实体类型（可选，快捷动作路由用）。 */
    default String entityType() {
        return null;
    }

    /** 关联实体 ID（可选）。 */
    default String entityId() {
        return null;
    }

    /** 所属项目（可选，前端路由定位用）。 */
    default String projectId() {
        return null;
    }
}
