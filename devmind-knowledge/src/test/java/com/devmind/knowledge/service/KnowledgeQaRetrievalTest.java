package com.devmind.knowledge.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** CAP-122 FR-02 召回分词单测。 */
class KnowledgeQaRetrievalTest {

    @Test
    void latinWordsAreLowercasedAndMerged() {
        List<String> terms = KnowledgeQaRetrieval.extractTerms("RabbitMQ 集群如何搭建 CLUSTER 配置");
        assertThat(terms).contains("rabbitmq", "cluster");
        assertThat(terms).contains("集群", "搭建", "配置");
        // 停用词被过滤
        assertThat(terms).doesNotContain("如何");
    }

    @Test
    void versionLikeTokensSurvive() {
        List<String> terms = KnowledgeQaRetrieval.extractTerms("rabbitmq-server 3.12 与 3.13.1 升级注意");
        assertThat(terms).contains("rabbitmq-server", "3.12", "3.13.1");
    }

    @Test
    void singleCharAndStopOnlyQuestionsYieldFewTerms() {
        assertThat(KnowledgeQaRetrieval.extractTerms("谢谢")).isEmpty();
        assertThat(KnowledgeQaRetrieval.extractTerms(null)).isEmpty();
        assertThat(KnowledgeQaRetrieval.extractTerms("   ")).isEmpty();
        assertThat(KnowledgeQaRetrieval.extractTerms("x")).isEmpty();
    }

    @Test
    void dedupKeepsFirstOccurrenceOrder() {
        List<String> terms = KnowledgeQaRetrieval.extractTerms("部署 部署 运维");
        assertThat(terms).containsExactly("部署", "运维");
    }

    @Test
    void termsAreCappedAtTwelve() {
        List<String> terms = KnowledgeQaRetrieval.extractTerms(
                "一二三四五六七八九十一二三四五六七八九十甲乙丙丁戊己庚辛");
        assertThat(terms.size()).isLessThanOrEqualTo(12);
    }
}
