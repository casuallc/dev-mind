package com.devmind.knowledge.dto;

import com.devmind.knowledge.model.KnowledgeQaMessageEntity;
import com.devmind.knowledge.model.KnowledgeQaSessionEntity;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * CAP-122 知识问答视图与请求 DTO。
 */
public final class KnowledgeQaViews {

    private KnowledgeQaViews() {
    }

    /** 会话视图：列表/详情共用；草稿在 SUCCEEDED 时返回解析后的 JSON。 */
    public record QaSessionView(String id, String title, String status,
                                String summaryStatus, String summaryError,
                                Map<String, Object> summaryDraft,
                                String collectedMaterialId,
                                Instant lastMessageAt, Instant createdAt, Instant updatedAt) {
        public static QaSessionView of(KnowledgeQaSessionEntity s, Map<String, Object> draft) {
            return new QaSessionView(s.getId(), s.getTitle(), s.getStatus(), s.getSummaryStatus(),
                    s.getSummaryError(), draft, s.getCollectedMaterialId(),
                    s.getLastMessageAt(), s.getCreatedAt(), s.getUpdatedAt());
        }
    }

    /** 消息视图：citations 为解析后的 JSON（items 注入清单 + cited 实际引用），未解析前原样 null。 */
    public record QaMessageView(String id, String sessionId, int seq, String role, String status,
                                String content, Map<String, Object> citations,
                                String aiRoute, String aiSessionId, String aiModel,
                                String error, Instant createdAt, Instant finishedAt) {
        public static QaMessageView of(KnowledgeQaMessageEntity m, Map<String, Object> citations) {
            return new QaMessageView(m.getId(), m.getSessionId(), m.getSeq(), m.getRole(),
                    m.getStatus(), m.getContent(), citations, m.getAiRoute(), m.getAiSessionId(),
                    m.getAiModel(), m.getError(), m.getCreatedAt(), m.getFinishedAt());
        }
    }

    /** 发消息响应：助手占位消息 + 用户消息。 */
    public record QaPostedMessagesView(QaMessageView assistant, QaMessageView user) {
    }

    public record CreateQaSessionRequest(String title) {
    }

    public record PostQaMessageRequest(String content) {
    }

    public record ArchiveQaSessionRequest(Boolean archived) {
    }

    /** 回流收集请求：title/contentMd 必填，分类可选（缺省用 AI 建议值）。 */
    public record CollectQaSummaryRequest(String title, String contentMd,
                                          List<String> businessDomains, List<String> contentTypes) {
    }
}
