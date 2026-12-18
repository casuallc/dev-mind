package com.devmind.knowledge.service;

import com.devmind.common.knowledge.PublishedKnowledgeProvider;
import com.devmind.common.knowledge.PublishedKnowledgeProvider.PublishedKnowledgeHit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * CAP-122 FR-02 权限化知识检索注入：问题分词多路召回。
 *
 * <p>FR-21 的 {@code searchPublished} 是单关键字 contains 语义，整句提问几乎必零命中；
 * 这里把问题切成拉丁词（含数字/版本号）与 CJK 二元组，逐路召回后按命中词数合并排序。
 * 权限逐命中实时校验由 {@link PublishedKnowledgeProvider} 实现保证（actor 直传）。</p>
 */
public final class KnowledgeQaRetrieval {

    /** 二元组停用词：疑问/客套语对召回只有噪声。 */
    private static final Set<String> STOP_BIGRAMS = Set.of(
            "怎么", "什么", "如何", "请问", "一下", "哪些", "哪里", "哪个", "是否", "可以",
            "不能", "能不能", "我该", "我想", "需要", "告诉", "介绍", "知道", "为啥", "为什么",
            "多少", "怎样", "帮我", "谢谢");

    private static final int MAX_TERMS = 12;
    private static final int PER_TERM_LIMIT = 20;

    private KnowledgeQaRetrieval() {
    }

    /** 提取召回词：拉丁/数字词（>=2 字符，小写归一）+ CJK 二元组（去停用词），去重保序。 */
    public static List<String> extractTerms(String question) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        StringBuilder latin = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        String text = question.toLowerCase(Locale.ROOT);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isCjk(c)) {
                flushLatin(latin, terms);
                cjk.append(c);
            } else if (Character.isLetterOrDigit(c) || c == '.' || c == '-' || c == '_') {
                flushCjk(cjk, terms);
                latin.append(c);
            } else {
                flushLatin(latin, terms);
                flushCjk(cjk, terms);
            }
        }
        flushLatin(latin, terms);
        flushCjk(cjk, terms);
        List<String> out = new ArrayList<>(terms);
        return out.size() <= MAX_TERMS ? out : out.subList(0, MAX_TERMS);
    }

    /**
     * 多路召回合并且按命中词数降序。actor 权限校验在 provider 内逐命中执行。
     *
     * @param topN 返回上限（<=0 取 5）
     */
    public static List<PublishedKnowledgeHit> recall(PublishedKnowledgeProvider provider,
                                                     String actor, String question, int topN) {
        List<String> terms = extractTerms(question);
        if (terms.isEmpty()) {
            return List.of();
        }
        int take = topN <= 0 ? 5 : topN;
        Map<String, ScoredHit> hits = new LinkedHashMap<>();
        for (String term : terms) {
            List<PublishedKnowledgeHit> found;
            try {
                found = provider.searchPublished(actor, term, null, null, null, null, null,
                        PER_TERM_LIMIT);
            } catch (RuntimeException e) {
                continue; // 单词召回失败不拖垮整轮（provider 自身已 fail-closed 降级为空）
            }
            for (PublishedKnowledgeHit hit : found) {
                hits.computeIfAbsent(hit.itemRevisionId(), k -> new ScoredHit(hit)).score++;
            }
        }
        return hits.values().stream()
                .sorted((a, b) -> Integer.compare(b.score, a.score))
                .limit(take)
                .map(s -> s.hit)
                .toList();
    }

    private static void flushLatin(StringBuilder latin, Set<String> terms) {
        if (latin.length() >= 2) {
            terms.add(latin.toString());
        }
        latin.setLength(0);
    }

    /** CJK 连续段切二元组；单字尾巴不成词（噪声大）。 */
    private static void flushCjk(StringBuilder cjk, Set<String> terms) {
        for (int i = 0; i + 1 < cjk.length(); i++) {
            String bigram = cjk.substring(i, i + 2);
            if (!STOP_BIGRAMS.contains(bigram)) {
                terms.add(bigram);
            }
        }
        cjk.setLength(0);
    }

    private static boolean isCjk(char c) {
        Character.UnicodeBlock block = Character.UnicodeBlock.of(c);
        return block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || block == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS;
    }

    private static final class ScoredHit {
        private final PublishedKnowledgeHit hit;
        private int score;

        private ScoredHit(PublishedKnowledgeHit hit) {
            this.hit = hit;
        }
    }
}
