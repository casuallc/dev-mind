package com.devmind.common.agent;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * CAP-119 FR-20 对话转草稿：chat 模块以本 SPI 向知识模块提供问答会话清单与消息流水。
 *
 * <p>契约：实现方只暴露「可读消息」（user/assistant 非空正文），过滤实现内部事件；
 * 消费方（knowledge）经 ObjectProvider 探测，chat 模块未装配时能力不可用，不反向依赖。</p>
 */
public interface ChatTranscriptProvider {

    /** 会话摘要（按创建时间倒序）。 */
    record ChatSummary(String id, String title, String status, String owner,
                       Instant createdAt, Instant updatedAt) {
    }

    /** 单条可读消息；seq 为会话内单调递增序号（回溯定位用）。 */
    record ChatMessage(long seq, String type, String content, Instant createdAt) {
    }

    /** 完整流水（含会话头与按 seq 升序消息）。 */
    record ChatTranscript(String id, String title, String status, String owner,
                          List<ChatMessage> messages) {
    }

    /** 列出该用户创建的会话（至多 limit 条，倒序）。 */
    List<ChatSummary> listByOwner(String owner, int limit);

    /** 取会话完整流水；不存在返回 empty。 */
    Optional<ChatTranscript> find(String chatId);
}
