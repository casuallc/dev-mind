package com.devmind.knowledge.service;

import com.devmind.common.agent.ChatTranscriptProvider;
import com.devmind.common.exception.DevMindException;
import com.devmind.knowledge.dto.KnowledgeChatDraftCommands.ChatDraftRequest;
import com.devmind.knowledge.dto.KnowledgeItemCommands.ItemDraftRequest;
import com.devmind.knowledge.dto.KnowledgeViews.ItemDetailView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * KnowledgeChatDraftService：SPI 缺席 503、他人会话 404、所选序号必须是流水子集、
 * 草稿恒待核实且写入对话溯源（内存桩，无 Spring 容器）。
 */
class KnowledgeChatDraftServiceTest {

    private static final List<ChatTranscriptProvider.ChatMessage> MESSAGES = List.of(
            new ChatTranscriptProvider.ChatMessage(1, "user", "怎么配置超时？", Instant.now()),
            new ChatTranscriptProvider.ChatMessage(2, "assistant", "在 config 里设 timeout。", Instant.now()),
            new ChatTranscriptProvider.ChatMessage(4, "user", "谢谢", Instant.now()));

    private KnowledgeItemService items;
    private KnowledgeAuthorizationService authorization;
    private KnowledgeAuditService audit;
    private ObjectProvider<ChatTranscriptProvider> providerProvider;
    private StubProvider provider;
    private KnowledgeChatDraftService service;

    @BeforeEach
    void setUp() {
        items = mock(KnowledgeItemService.class);
        authorization = mock(KnowledgeAuthorizationService.class);
        audit = mock(KnowledgeAuditService.class);
        provider = new StubProvider();
        @SuppressWarnings("unchecked")
        ObjectProvider<ChatTranscriptProvider> pp = mock(ObjectProvider.class);
        providerProvider = pp;
        when(providerProvider.getIfAvailable()).thenReturn(provider);
        when(authorization.actor()).thenReturn("alice");
        when(authorization.isAdmin()).thenReturn(false);
        when(items.create(any())).thenReturn(new ItemDetailView(null, List.of()));
        service = new KnowledgeChatDraftService(providerProvider, items, authorization, audit);
    }

    @Test
    void listTranscriptsReturnsOwnChats() {
        provider.summaries = List.of(new ChatTranscriptProvider.ChatSummary(
                "chat_1", "超时问题", "FINISHED", "alice", Instant.now(), Instant.now()));
        List<ChatTranscriptProvider.ChatSummary> list = service.listTranscripts();
        assertEquals(1, list.size());
        assertEquals("chat_1", list.get(0).id());
    }

    @Test
    void providerAbsentYieldsServiceUnavailable() {
        when(providerProvider.getIfAvailable()).thenReturn(null);
        DevMindException e = assertThrows(DevMindException.class, service::listTranscripts);
        assertEquals("SERVICE_UNAVAILABLE", e.getErrorCode().name());
    }

    @Test
    void transcriptForbidsNonOwnerAndAllowsAdmin() {
        provider.transcript = new ChatTranscriptProvider.ChatTranscript(
                "chat_1", "超时问题", "FINISHED", "bob", MESSAGES);

        DevMindException e = assertThrows(DevMindException.class,
                () -> service.transcript("chat_1"));
        assertEquals("NOT_FOUND", e.getErrorCode().name());

        when(authorization.isAdmin()).thenReturn(true);
        assertEquals("chat_1", service.transcript("chat_1").id());
    }

    @Test
    void createDraftMapsProvenanceAndNeedsVerification() {
        provider.transcript = new ChatTranscriptProvider.ChatTranscript(
                "chat_1", "超时问题", "FINISHED", "alice", MESSAGES);
        ChatDraftRequest request = new ChatDraftRequest("chat_1", List.of(1L, 2L),
                "超时配置指南", "在 config 里设 timeout。", null,
                List.of(), null, List.of(), null);
        service.createDraft(request);

        ArgumentCaptor<ItemDraftRequest> captor = ArgumentCaptor.forClass(ItemDraftRequest.class);
        verify(items).create(captor.capture());
        ItemDraftRequest sent = captor.getValue();
        assertEquals("chat_1", sent.upstreamChatId());
        assertEquals(List.of(1L, 2L), sent.upstreamChatSeqs());
        assertEquals(Boolean.TRUE, sent.needsVerification());
        assertEquals("超时配置指南", sent.title());
        verify(audit).record(any(), any(), any(), any(), any(Boolean.class), any());
    }

    @Test
    void createDraftRejectsSeqOutsideTranscriptAndEmptySelection() {
        provider.transcript = new ChatTranscriptProvider.ChatTranscript(
                "chat_1", "超时问题", "FINISHED", "alice", MESSAGES);

        ChatDraftRequest bad = new ChatDraftRequest("chat_1", List.of(1L, 99L),
                "标题", "结论", null, List.of(), null, List.of(), null);
        DevMindException e = assertThrows(DevMindException.class,
                () -> service.createDraft(bad));
        assertEquals("BAD_REQUEST", e.getErrorCode().name());
        assertTrue(e.getMessage().contains("99"));

        ChatDraftRequest empty = new ChatDraftRequest("chat_1", List.of(),
                "标题", "结论", null, List.of(), null, List.of(), null);
        assertThrows(DevMindException.class, () -> service.createDraft(empty));
    }

    @Test
    void createDraftRequiresTitleAndConclusion() {
        provider.transcript = new ChatTranscriptProvider.ChatTranscript(
                "chat_1", "超时问题", "FINISHED", "alice", MESSAGES);
        ChatDraftRequest blankTitle = new ChatDraftRequest("chat_1", List.of(1L),
                "  ", "结论", null, List.of(), null, List.of(), null);
        assertThrows(DevMindException.class, () -> service.createDraft(blankTitle));
        ChatDraftRequest blankConclusion = new ChatDraftRequest("chat_1", List.of(1L),
                "标题", null, null, List.of(), null, List.of(), null);
        assertThrows(DevMindException.class, () -> service.createDraft(blankConclusion));
    }

    /** 内存 SPI 桩：会话清单与流水字段直接赋值。 */
    private static final class StubProvider implements ChatTranscriptProvider {
        private List<ChatSummary> summaries = List.of();
        private ChatTranscript transcript;

        @Override
        public List<ChatSummary> listByOwner(String owner, int limit) {
            return summaries;
        }

        @Override
        public Optional<ChatTranscript> find(String chatId) {
            return Optional.ofNullable(transcript);
        }
    }
}
