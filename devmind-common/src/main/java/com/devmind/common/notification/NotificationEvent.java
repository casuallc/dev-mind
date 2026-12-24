package com.devmind.common.notification;

import java.time.Instant;

/**
 * 通知事件（CAP-06 钩子）。MVP 只落日志；后续接入 IM/邮件时 Publisher 实现在本模块替换。
 *
 * @param kind      事件类型：SESSION_STARTED / SESSION_DONE / SESSION_FAILED / WAITING_AUTH / WAITING_INPUT / INPUT_TIMEOUT
 * @param sessionId 会话 ID
 * @param title     通知标题
 * @param content   通知正文
 * @param recipient 接收人用户名（CAP-127）：个人会话/问答指向归属人；null/blank = 由通知中心按平台级解析
 * @param at        事件时间
 */
public record NotificationEvent(String kind, String sessionId, String title, String content,
                                String recipient, Instant at) {

    /** 兼容旧调用：不指定接收人（平台级事件由通知中心发管理员）。 */
    public static NotificationEvent of(String kind, String sessionId, String title, String content) {
        return new NotificationEvent(kind, sessionId, title, content, null, Instant.now());
    }

    /** CAP-127：指定接收人（个人会话/问答事件的归属人）。 */
    public static NotificationEvent of(String kind, String sessionId, String title, String content,
                                       String recipient) {
        String r = recipient == null || recipient.isBlank() ? null : recipient;
        return new NotificationEvent(kind, sessionId, title, content, r, Instant.now());
    }
}
