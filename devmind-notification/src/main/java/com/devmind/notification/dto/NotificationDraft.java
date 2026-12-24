package com.devmind.notification.dto;

import com.devmind.notification.model.NotificationLevel;
import java.util.List;

/**
 * 通知草稿（内部/测试 emit 用）：等级 + 内容 + 关联实体 + 快捷动作 + 接收人。
 *
 * @param recipient 接收人（CAP-127）：显式接收人=仅该用户一条；null=按 projectId 扇出项目成员 / 平台级发管理员
 *                  （CAP-62 FR-04 定向通知即显式接收人）
 */
public record NotificationDraft(
        NotificationLevel level,
        String eventType,
        String title,
        String body,
        String entityType,
        String entityId,
        String projectId,
        List<ActionDef> actions,
        String recipient) {

    /** 兼容构造：不指定接收人（由 emit 按 projectId/平台规则解析扇出）。 */
    public NotificationDraft(NotificationLevel level, String eventType, String title, String body,
                             String entityType, String entityId, String projectId, List<ActionDef> actions) {
        this(level, eventType, title, body, entityType, entityId, projectId, actions, null);
    }
}
