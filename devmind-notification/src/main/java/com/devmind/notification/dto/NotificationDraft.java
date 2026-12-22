package com.devmind.notification.dto;

import com.devmind.notification.model.NotificationLevel;
import java.util.List;

/**
 * 通知草稿（内部/测试 emit 用）：等级 + 内容 + 关联实体 + 快捷动作 + 接收人。
 *
 * @param recipient 接收人（CAP-62 FR-04）：null=广播全员可见；非空=仅该用户可见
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

    /** 兼容构造：广播通知（recipient=null）。 */
    public NotificationDraft(NotificationLevel level, String eventType, String title, String body,
                             String entityType, String entityId, String projectId, List<ActionDef> actions) {
        this(level, eventType, title, body, entityType, entityId, projectId, actions, null);
    }
}
