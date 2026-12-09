package com.devmind.chat.service;

import com.devmind.common.agent.ChatTranscriptProvider;
import com.devmind.chat.model.ChatEventEntity;
import com.devmind.chat.repo.ChatEventRepository;
import com.devmind.chat.repo.ChatSessionRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * CAP-119 FR-20：{@link ChatTranscriptProvider} 实现——向知识模块暴露问答会话清单
 * 与可读消息流水（仅 user/assistant 非空正文），供「对话转草稿」选择消息回溯。
 */
@Component
public class ChatTranscriptProviderImpl implements ChatTranscriptProvider {

    private static final String USER = "user";
    private static final String ASSISTANT = "assistant";

    private final ChatSessionRepository sessions;
    private final ChatEventRepository events;

    public ChatTranscriptProviderImpl(ChatSessionRepository sessions,
                                      ChatEventRepository events) {
        this.sessions = sessions;
        this.events = events;
    }

    @Override
    public List<ChatSummary> listByOwner(String owner, int limit) {
        return sessions.findByCreatedByOrderByCreatedAtDesc(owner,
                        PageRequest.of(0, Math.max(limit, 1)))
                .stream()
                .map(e -> new ChatSummary(e.getId(), e.getTitle(), e.getStatus(),
                        e.getCreatedBy(), e.getCreatedAt(), e.getUpdatedAt()))
                .toList();
    }

    @Override
    public Optional<ChatTranscript> find(String chatId) {
        return sessions.findById(chatId).map(session -> {
            List<ChatMessage> messages = events
                    .findByChatIdAndSeqGreaterThanOrderBySeqAsc(chatId, -1L).stream()
                    .filter(e -> (USER.equals(e.getType()) || ASSISTANT.equals(e.getType()))
                            && e.getContent() != null && !e.getContent().isBlank())
                    .map(this::message)
                    .toList();
            return new ChatTranscript(session.getId(), session.getTitle(), session.getStatus(),
                    session.getCreatedBy(), messages);
        });
    }

    private ChatMessage message(ChatEventEntity event) {
        return new ChatMessage(event.getSeq() == null ? 0 : event.getSeq(),
                event.getType(), event.getContent().trim(), event.getCreatedAt());
    }
}
