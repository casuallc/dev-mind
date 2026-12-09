package com.devmind.knowledge.service;

import com.devmind.common.agent.ChatTranscriptProvider;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.KnowledgeChatDraftCommands.ChatDraftRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * CAP-119 FR-20 对话转草稿：贡献者从自己的问答会话中选择消息与已确认结论，
 * 转为知识草稿（需核实标记恒为真，补证后才能发布）。
 * 对话数据经 {@link ChatTranscriptProvider} SPI 读取，chat 模块缺席时能力不可用（503）。
 */
@Service
public class KnowledgeChatDraftService {

    private static final int LIST_LIMIT = 50;
    private static final int MAX_SELECTED_MESSAGES = 200;

    private final ObjectProvider<ChatTranscriptProvider> providerProvider;
    private final KnowledgeItemService items;
    private final KnowledgeAuthorizationService authorization;
    private final KnowledgeAuditService audit;

    public KnowledgeChatDraftService(ObjectProvider<ChatTranscriptProvider> providerProvider,
                                     KnowledgeItemService items,
                                     KnowledgeAuthorizationService authorization,
                                     KnowledgeAuditService audit) {
        this.providerProvider = providerProvider;
        this.items = items;
        this.authorization = authorization;
        this.audit = audit;
    }

    /** 列出当前用户自己的问答会话（至多 {@value #LIST_LIMIT} 条，倒序）。 */
    public List<ChatTranscriptProvider.ChatSummary> listTranscripts() {
        return provider().listByOwner(authorization.actor(), LIST_LIMIT);
    }

    /** 取会话消息流水；非本人且非管理员统一 404（不暴露他人会话存在性）。 */
    public ChatTranscriptProvider.ChatTranscript transcript(String chatId) {
        String actor = authorization.actor();
        String id = requireChatId(chatId);
        ChatTranscriptProvider.ChatTranscript transcript = provider().find(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "对话不存在或无权访问"));
        if (!actor.equals(transcript.owner()) && !authorization.isAdmin()) {
            audit.record(actor, "chat-transcript", id, "READ", false, "NOT_OWNER");
            throw new DevMindException(ErrorCode.NOT_FOUND, "对话不存在或无权访问");
        }
        return transcript;
    }

    /** 转草稿：所选消息必须是该会话可读消息的子集；草稿恒为待核实，溯源写入修订。 */
    public ItemDetailView createDraft(ChatDraftRequest request) {
        String actor = authorization.actor();
        String chatId = requireChatId(request == null ? null : request.chatId());
        ChatTranscriptProvider.ChatTranscript transcript = transcript(chatId);
        List<Long> seqs = validateSeqs(request.seqs(), transcript);
        if (request.title() == null || request.title().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "标题不能为空");
        }
        if (request.conclusion() == null || request.conclusion().isBlank()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "知识结论不能为空");
        }
        ItemDraftRequest draft = new ItemDraftRequest(request.title(), request.conclusion(),
                request.applicabilitySummary(),
                request.businessDomains(), request.primaryBusinessDomain(),
                request.contentTypes(), request.primaryContentType(),
                null, null, null,
                null, null, null,
                Boolean.TRUE,
                chatId, seqs);
        ItemDetailView detail = items.create(draft);
        audit.record(actor, "chat-transcript", chatId, "CREATE_DRAFT", true,
                detail.revisions().isEmpty() ? null : detail.revisions().get(0).id());
        return detail;
    }

    private List<Long> validateSeqs(List<Long> seqs, ChatTranscriptProvider.ChatTranscript transcript) {
        if (seqs == null || seqs.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "至少选择一条对话消息");
        }
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        Set<Long> available = transcript.messages().stream()
                .map(ChatTranscriptProvider.ChatMessage::seq)
                .collect(java.util.stream.Collectors.toSet());
        for (Long seq : seqs) {
            if (seq == null || seq < 0 || !available.contains(seq)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "所选消息序号不在对话流水内: " + seq);
            }
            unique.add(seq);
        }
        if (unique.size() > MAX_SELECTED_MESSAGES) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "所选对话消息最多 " + MAX_SELECTED_MESSAGES + " 条");
        }
        return List.copyOf(unique);
    }

    private ChatTranscriptProvider provider() {
        ChatTranscriptProvider provider = providerProvider.getIfAvailable();
        if (provider == null) {
            throw new DevMindException(ErrorCode.SERVICE_UNAVAILABLE, "问答会话能力不可用（chat 模块未装配）");
        }
        return provider;
    }

    private static String requireChatId(String chatId) {
        if (chatId == null || chatId.isBlank() || chatId.trim().length() > 32) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "chatId 不能为空且不超过 32 字符");
        }
        return chatId.trim();
    }
}
