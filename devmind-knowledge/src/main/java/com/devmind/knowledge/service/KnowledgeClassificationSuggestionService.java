package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeRevisionDomainEntity;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionDomainRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * CAP-119 FR-14 分类建议落库：AI 分析产出的业务领域/内容类型只写
 * {@code value_source=SUGGESTED}，与原文值（ORIGINAL）、人工确认值（CONFIRMED）分列保存，
 * 互不覆盖。未知或已停用的字典项直接忽略（不能把模型幻觉写进分类表）；非必要步骤的
 * 建议缺失不阻断分析。
 */
@Service
public class KnowledgeClassificationSuggestionService {

    private final KnowledgeRevisionDomainRepository revisionDomains;
    private final KnowledgeRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;

    public KnowledgeClassificationSuggestionService(KnowledgeRevisionDomainRepository revisionDomains,
                                                     KnowledgeRevisionContentTypeRepository revisionContentTypes,
                                                     KnowledgeBusinessDomainRepository domains,
                                                     KnowledgeContentTypeRepository contentTypes) {
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.domains = domains;
        this.contentTypes = contentTypes;
    }

    /**
     * 幂等写入建议分类：已存在同 code 的任意来源行（含人工确认）不重复写，重跑分析只补差集。
     * @return 实际新增的条数
     */
    @Transactional
    public int suggest(String revisionId, Object classification) {
        if (revisionId == null || !(classification instanceof java.util.Map<?, ?> map)) {
            return 0;
        }
        Set<String> requestedDomains = codes(map.get("businessDomains"));
        Set<String> requestedTypes = codes(map.get("contentTypes"));
        int written = 0;

        Set<String> existingDomains = revisionDomains.findByRevisionId(revisionId).stream()
                .map(KnowledgeRevisionDomainEntity::getCode).collect(Collectors.toSet());
        Set<String> activeDomains = domains.findByStatusOrderBySortNoAsc(
                        KnowledgeBusinessDomainEntity.STATUS_ACTIVE).stream()
                .map(KnowledgeBusinessDomainEntity::getCode).collect(Collectors.toSet());
        boolean primaryTaken = revisionDomains.findByRevisionId(revisionId).stream()
                .anyMatch(d -> d.isPrimaryFlag()
                        && KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(d.getValueSource()));
        for (String code : requestedDomains) {
            if (!activeDomains.contains(code) || existingDomains.contains(code)) {
                continue;
            }
            revisionDomains.save(new KnowledgeRevisionDomainEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED, !primaryTaken && written == 0));
            existingDomains.add(code);
            written++;
        }

        Set<String> existingTypes = revisionContentTypes.findByRevisionId(revisionId).stream()
                .map(KnowledgeRevisionContentTypeEntity::getCode).collect(Collectors.toSet());
        Set<String> activeTypes = contentTypes.findByStatusOrderBySortNoAsc(
                        KnowledgeContentTypeEntity.STATUS_ACTIVE).stream()
                .map(KnowledgeContentTypeEntity::getCode).collect(Collectors.toSet());
        boolean typePrimaryTaken = revisionContentTypes.findByRevisionId(revisionId).stream()
                .anyMatch(c -> c.isPrimaryFlag()
                        && KnowledgeRevisionDomainEntity.SOURCE_CONFIRMED.equals(c.getValueSource()));
        int typeWritten = 0;
        for (String code : requestedTypes) {
            if (!activeTypes.contains(code) || existingTypes.contains(code)) {
                continue;
            }
            revisionContentTypes.save(new KnowledgeRevisionContentTypeEntity(revisionId, code,
                    KnowledgeRevisionDomainEntity.SOURCE_SUGGESTED, !typePrimaryTaken && typeWritten == 0));
            existingTypes.add(code);
            typeWritten++;
        }
        return written + typeWritten;
    }

    private static Set<String> codes(Object raw) {
        Set<String> codes = new LinkedHashSet<>();
        if (!(raw instanceof List<?> list)) {
            return codes;
        }
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            String code = String.valueOf(item).trim().toUpperCase(Locale.ROOT);
            if (!code.isEmpty()) {
                codes.add(code);
            }
        }
        return codes;
    }
}
