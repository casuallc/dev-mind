package com.devmind.knowledge.model;

/** CAP-119 FR-05：知识条目与条目修订共用状态口径；发布修订不可改写，变更须新建草稿。 */
public final class KnowledgeItemStatus {

    public static final String DRAFT = "DRAFT";
    public static final String PENDING_REVIEW = "PENDING_REVIEW";
    public static final String PUBLISHED = "PUBLISHED";
    public static final String ARCHIVED = "ARCHIVED";

    /** 审核动作。 */
    public static final String ACTION_PUBLISH = "PUBLISH";
    public static final String ACTION_RETURN = "RETURN";
    public static final String ACTION_ARCHIVE = "ARCHIVE";

    private KnowledgeItemStatus() {
    }
}
