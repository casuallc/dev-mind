package com.devmind.knowledge.controller;

import com.devmind.common.agent.ChatTranscriptProvider;
import com.devmind.knowledge.dto.KnowledgeChatDraftCommands.ChatDraftRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import com.devmind.knowledge.service.KnowledgeChatDraftService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * CAP-119 FR-20 对话转草稿 REST API：列出本人问答会话、查看消息流水、
 * 选择消息与已确认结论转知识草稿。权限判定全在服务层（非本人会话统一 404）。
 */
@RestController
@RequestMapping("/api/knowledge-ingest")
public class KnowledgeChatDraftController {

    private final KnowledgeChatDraftService chatDrafts;

    public KnowledgeChatDraftController(KnowledgeChatDraftService chatDrafts) {
        this.chatDrafts = chatDrafts;
    }

    @GetMapping("/chat-transcripts")
    public List<ChatTranscriptProvider.ChatSummary> transcripts() {
        return chatDrafts.listTranscripts();
    }

    @GetMapping("/chat-transcripts/{chatId}")
    public ChatTranscriptProvider.ChatTranscript transcript(@PathVariable String chatId) {
        return chatDrafts.transcript(chatId);
    }

    @PostMapping("/chat-drafts")
    public ItemDetailView createDraft(@RequestBody ChatDraftRequest request) {
        return chatDrafts.createDraft(request);
    }
}
