package com.devmind.common.knowledge;

import java.util.List;

/**
 * CAP-119 FR-21 权限化知识输出：向文档/问答/方案生成等下游模块暴露经授权的
 * 已发布知识及修订。命中即表示 actor 可读结论（结论授权或证据实时可读交集），
 * 证据位置仅在 actor 可读取证据时随结果返回。消费方用 {@code ObjectProvider}
 * 探测注入；知识模块缺席时按无命中降级。
 */
public interface PublishedKnowledgeProvider {

    /** 证据指针：定位到具体资料修订与原文位置（章节/页码/单元格/行号）。 */
    record EvidencePointer(String materialRevisionId, String locatorType, String locator) {
    }

    /** 已发布知识命中。businessDomains/contentTypes 为全部分类编码（含非主分类）。 */
    record PublishedKnowledgeHit(String itemId, String itemRevisionId, String title,
                                 String conclusion, String applicabilitySummary,
                                 List<String> businessDomains, List<String> contentTypes,
                                 boolean evidenceVisible,
                                 List<EvidencePointer> evidence) {
    }

    /**
     * 以指定操作者身份检索经授权的已发布知识。
     * keyword 与各筛选均为可选且为 AND 关系；全部为空返回空清单。
     * product/version/env 只匹配条目适用性明细（EQ/IN/RANGE/ALL，未知不等于通用）。
     *
     * @param limit 返回上限（&lt;=0 取默认 20，&gt;100 截到 100）
     */
    List<PublishedKnowledgeHit> searchPublished(String actor, String keyword, String domain,
                                                String contentType, String product, String version,
                                                String env, int limit);
}
