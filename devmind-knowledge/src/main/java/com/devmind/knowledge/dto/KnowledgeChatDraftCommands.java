package com.devmind.knowledge.dto;

import java.util.List;

/** CAP-119 FR-20 对话转草稿命令（REST 请求体）。 */
public final class KnowledgeChatDraftCommands {

    private KnowledgeChatDraftCommands() {
    }

    /**
     * 对话转草稿请求：chatId 必须指向当前用户可读（本人或管理员）的问答会话；
     * seqs 为所选消息序号（必须是该会话可读消息的子集）；结论由贡献者填写确认后转草稿。
     * 分类字段与 FR-05 人工草稿同规则（CONFIRMED 保存）。
     */
    public record ChatDraftRequest(String chatId, List<Long> seqs,
                                   String title, String conclusion,
                                   String applicabilitySummary,
                                   List<String> businessDomains, String primaryBusinessDomain,
                                   List<String> contentTypes, String primaryContentType) {
    }
}
