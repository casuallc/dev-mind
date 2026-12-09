package com.devmind.knowledge.service;

import com.devmind.common.knowledge.PublishedKnowledgeProvider;
import com.devmind.knowledge.model.KnowledgeEvidenceEntity;
import com.devmind.knowledge.model.KnowledgeItemApplicabilityEntity;
import com.devmind.knowledge.model.KnowledgeItemEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionDomainEntity;
import com.devmind.knowledge.model.KnowledgeItemRevisionEntity;
import com.devmind.knowledge.model.KnowledgeItemStatus;
import com.devmind.knowledge.repo.KnowledgeEvidenceRepository;
import com.devmind.knowledge.repo.KnowledgeItemApplicabilityRepository;
import com.devmind.knowledge.repo.KnowledgeItemRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionDomainRepository;
import com.devmind.knowledge.repo.KnowledgeItemRevisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * CAP-119 FR-21 SPI 实现：向文档/问答/方案生成等下游模块输出经授权的已发布知识。
 * 只遍历已发布指针路径；权限按指定操作者实时判定（结论授权或证据可读交集），
 * 证据指针仅在证据可见时随命中返回。全部检查失败关闭。
 */
@Component
public class PublishedKnowledgeProviderImpl implements PublishedKnowledgeProvider {

    private static final Logger log = LoggerFactory.getLogger(PublishedKnowledgeProviderImpl.class);
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final KnowledgeItemRepository itemRepo;
    private final KnowledgeItemRevisionRepository itemRevisionRepo;
    private final KnowledgeItemRevisionDomainRepository revisionDomains;
    private final KnowledgeItemRevisionContentTypeRepository revisionContentTypes;
    private final KnowledgeItemApplicabilityRepository applicability;
    private final KnowledgeEvidenceRepository evidences;
    private final KnowledgeItemAuthorizationService itemAuthorization;

    public PublishedKnowledgeProviderImpl(KnowledgeItemRepository itemRepo,
                                          KnowledgeItemRevisionRepository itemRevisionRepo,
                                          KnowledgeItemRevisionDomainRepository revisionDomains,
                                          KnowledgeItemRevisionContentTypeRepository revisionContentTypes,
                                          KnowledgeItemApplicabilityRepository applicability,
                                          KnowledgeEvidenceRepository evidences,
                                          KnowledgeItemAuthorizationService itemAuthorization) {
        this.itemRepo = itemRepo;
        this.itemRevisionRepo = itemRevisionRepo;
        this.revisionDomains = revisionDomains;
        this.revisionContentTypes = revisionContentTypes;
        this.applicability = applicability;
        this.evidences = evidences;
        this.itemAuthorization = itemAuthorization;
    }

    @Override
    public List<PublishedKnowledgeHit> searchPublished(String actor, String keyword, String domain,
                                                       String contentType, String product,
                                                       String version, String env, int limit) {
        if (isBlank(actor)) {
            return List.of();
        }
        String kw = trim(keyword);
        String domainFilter = trim(domain);
        String typeFilter = trim(contentType);
        String productFilter = trim(product);
        String versionFilter = trim(version);
        String envFilter = trim(env);
        if (kw == null && domainFilter == null && typeFilter == null
                && productFilter == null && versionFilter == null && envFilter == null) {
            return List.of();
        }
        String needle = kw == null ? null : kw.toLowerCase(Locale.ROOT);
        int take = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        try {
            List<KnowledgeItemRevisionEntity> candidates = publishedCandidates();
            List<String> ids = candidates.stream().map(KnowledgeItemRevisionEntity::getId).toList();
            Map<String, List<String>> domainsByRevision = ids.isEmpty()
                    ? Map.of() : groupCodes(revisionDomains.findByItemRevisionIdIn(ids));
            Map<String, List<String>> typesByRevision = ids.isEmpty()
                    ? Map.of() : groupTypeCodes(revisionContentTypes.findByItemRevisionIdIn(ids));
            Map<String, List<KnowledgeItemApplicabilityEntity>> applicabilityByRevision =
                    ids.isEmpty() ? Map.of() : groupApplicability(applicability.findByItemRevisionIdIn(ids));
            Map<String, List<KnowledgeEvidenceEntity>> evidenceByRevision = ids.isEmpty()
                    ? Map.of() : groupEvidence(evidences.findByItemRevisionIdInOrderByIdAsc(ids));
            List<PublishedKnowledgeHit> hits = new ArrayList<>();
            for (KnowledgeItemRevisionEntity revision : candidates) {
                if (!itemAuthorization.canReadAs(revision, actor)) {
                    continue;
                }
                List<String> domainCodes =
                        domainsByRevision.getOrDefault(revision.getId(), List.of());
                List<String> typeCodes = typesByRevision.getOrDefault(revision.getId(), List.of());
                if (!codeMatches(domainCodes, domainFilter) || !codeMatches(typeCodes, typeFilter)) {
                    continue;
                }
                List<KnowledgeItemApplicabilityEntity> rows =
                        applicabilityByRevision.getOrDefault(revision.getId(), List.of());
                if (!applicabilityMatches(rows, productFilter, versionFilter, envFilter)) {
                    continue;
                }
                if (needle != null && !contains(needle, revision.getTitle())
                        && !contains(needle, revision.getConclusion())
                        && !contains(needle, revision.getApplicabilitySummary())) {
                    continue;
                }
                boolean evidenceVisible = itemAuthorization.evidenceVisibleAs(revision, actor);
                List<EvidencePointer> pointers = evidenceVisible
                        ? evidenceByRevision.getOrDefault(revision.getId(), List.of()).stream()
                                .map(e -> new EvidencePointer(e.getMaterialRevisionId(),
                                        e.getLocatorType(), e.getLocator()))
                                .toList()
                        : List.of();
                hits.add(new PublishedKnowledgeHit(revision.getItemId(), revision.getId(),
                        revision.getTitle(), revision.getConclusion(),
                        revision.getApplicabilitySummary(), domainCodes, typeCodes,
                        evidenceVisible, pointers));
                if (hits.size() >= take) {
                    break;
                }
            }
            return hits;
        } catch (RuntimeException e) {
            log.warn("已发布知识检索失败，按无命中降级: actor={} errorType={}",
                    actor, e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 已发布候选修订：走条目已发布指针路径（与检索端默认口径一致）。 */
    private List<KnowledgeItemRevisionEntity> publishedCandidates() {
        List<KnowledgeItemRevisionEntity> out = new ArrayList<>();
        for (KnowledgeItemEntity item : itemRepo.findAllByOrderByUpdatedAtDesc()) {
            if (!KnowledgeItemStatus.PUBLISHED.equals(item.getStatus())
                    || item.getCurrentPublishedRevisionId() == null) {
                continue;
            }
            KnowledgeItemRevisionEntity revision = itemRevisionRepo
                    .findById(item.getCurrentPublishedRevisionId()).orElse(null);
            if (revision != null && KnowledgeItemStatus.PUBLISHED.equals(revision.getStatus())) {
                out.add(revision);
            }
        }
        return out;
    }

    private static Map<String, List<String>> groupCodes(
            List<KnowledgeItemRevisionDomainEntity> rows) {
        Map<String, List<String>> grouped = new HashMap<>();
        for (KnowledgeItemRevisionDomainEntity row : rows) {
            grouped.computeIfAbsent(row.getItemRevisionId(), k -> new ArrayList<>()).add(row.getCode());
        }
        return grouped;
    }

    private static Map<String, List<String>> groupTypeCodes(
            List<KnowledgeItemRevisionContentTypeEntity> rows) {
        Map<String, List<String>> grouped = new HashMap<>();
        for (KnowledgeItemRevisionContentTypeEntity row : rows) {
            grouped.computeIfAbsent(row.getItemRevisionId(), k -> new ArrayList<>()).add(row.getCode());
        }
        return grouped;
    }

    private static Map<String, List<KnowledgeItemApplicabilityEntity>> groupApplicability(
            List<KnowledgeItemApplicabilityEntity> rows) {
        Map<String, List<KnowledgeItemApplicabilityEntity>> grouped = new HashMap<>();
        for (KnowledgeItemApplicabilityEntity row : rows) {
            grouped.computeIfAbsent(row.getItemRevisionId(), k -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    private static Map<String, List<KnowledgeEvidenceEntity>> groupEvidence(
            List<KnowledgeEvidenceEntity> rows) {
        Map<String, List<KnowledgeEvidenceEntity>> grouped = new HashMap<>();
        for (KnowledgeEvidenceEntity row : rows) {
            grouped.computeIfAbsent(row.getItemRevisionId(), k -> new ArrayList<>()).add(row);
        }
        return grouped;
    }

    /** 适用性筛选：每个设置了筛选的维度都必须命中（维度无明细=未声明，不命中）。 */
    private static boolean applicabilityMatches(List<KnowledgeItemApplicabilityEntity> rows,
                                                String product, String version, String env) {
        if (product == null && version == null && env == null) {
            return true;
        }
        return dimensionMatches(rows, "PRODUCT", product)
                && dimensionMatches(rows, "VERSION", version)
                && dimensionMatches(rows, "ENV", env);
    }

    private static boolean dimensionMatches(List<KnowledgeItemApplicabilityEntity> rows,
                                            String dimension, String filter) {
        if (filter == null) {
            return true;
        }
        return ApplicabilityMatcher.matches(rows.stream()
                .filter(r -> dimension.equals(r.getDimension()))
                .toList(), filter);
    }

    private static boolean codeMatches(List<String> codes, String filter) {
        if (filter == null) {
            return true;
        }
        for (String code : codes) {
            if (code != null && code.equalsIgnoreCase(filter)) {
                return true;
            }
        }
        return false;
    }

    private static boolean contains(String needle, String text) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String trim(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
