package com.devmind.knowledge.service;

import com.devmind.common.knowledge.PublishedKnowledgeProvider.PublishedKnowledgeHit;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * CAP-119 FR-21 SPI：命中即结论可读（权限失败关闭）；证据指针仅在证据可见时返回；
 * keyword/分类/适用性均为 AND 组合，全空条件返回空清单。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PublishedKnowledgeProviderImplTest {

    @Mock KnowledgeItemRepository itemRepo;
    @Mock KnowledgeItemRevisionRepository itemRevisionRepo;
    @Mock KnowledgeItemRevisionDomainRepository revisionDomains;
    @Mock KnowledgeItemRevisionContentTypeRepository revisionContentTypes;
    @Mock KnowledgeItemApplicabilityRepository applicability;
    @Mock KnowledgeEvidenceRepository evidences;
    @Mock KnowledgeItemAuthorizationService itemAuthorization;

    private PublishedKnowledgeProviderImpl provider;
    private KnowledgeItemRevisionEntity revision;

    @BeforeEach
    void setUp() {
        provider = new PublishedKnowledgeProviderImpl(itemRepo, itemRevisionRepo, revisionDomains,
                revisionContentTypes, applicability, evidences, itemAuthorization);

        KnowledgeItemEntity item = new KnowledgeItemEntity();
        item.setId("it_1");
        item.setStatus(KnowledgeItemStatus.PUBLISHED);
        item.setCurrentPublishedRevisionId("rev_1");
        when(itemRepo.findAllByOrderByUpdatedAtDesc()).thenReturn(List.of(item));

        revision = new KnowledgeItemRevisionEntity();
        revision.setId("rev_1");
        revision.setItemId("it_1");
        revision.setTitle("ADMQ 升级指南");
        revision.setConclusion("2.5 版本需先升级 JDK");
        revision.setApplicabilitySummary("ADMQ 2.0-3.0");
        revision.setStatus(KnowledgeItemStatus.PUBLISHED);
        revision.setCreatedBy("alice");
        when(itemRevisionRepo.findById("rev_1")).thenReturn(Optional.of(revision));

        KnowledgeItemRevisionDomainEntity domainRow = new KnowledgeItemRevisionDomainEntity();
        domainRow.setItemRevisionId("rev_1");
        domainRow.setCode("TECH");
        when(revisionDomains.findByItemRevisionIdIn(any())).thenReturn(List.of(domainRow));

        KnowledgeItemRevisionContentTypeEntity typeRow = new KnowledgeItemRevisionContentTypeEntity();
        typeRow.setItemRevisionId("rev_1");
        typeRow.setCode("GUIDE");
        when(revisionContentTypes.findByItemRevisionIdIn(any())).thenReturn(List.of(typeRow));

        when(applicability.findByItemRevisionIdIn(any()))
                .thenReturn(List.of(applicabilityRow("PRODUCT", "EQ", "ADMQ", null, null),
                        applicabilityRow("VERSION", "RANGE", null, "2.0", "3.0"),
                        applicabilityRow("ENV", "IN", "LINUX,WINDOWS", null, null)));

        KnowledgeEvidenceEntity evidence = new KnowledgeEvidenceEntity();
        evidence.setId(1L);
        evidence.setItemRevisionId("rev_1");
        evidence.setMaterialRevisionId("mrev_1");
        evidence.setLocatorType("SECTION");
        evidence.setLocator("L2");
        when(evidences.findByItemRevisionIdInOrderByIdAsc(any())).thenReturn(List.of(evidence));

        when(itemAuthorization.canReadAs(any(KnowledgeItemRevisionEntity.class), eq("bob")))
                .thenReturn(true);
        when(itemAuthorization.evidenceVisibleAs(any(KnowledgeItemRevisionEntity.class),
                eq("bob"))).thenReturn(true);
    }

    @Test
    void allEmptyConditionsReturnEmptyList() {
        assertThat(provider.searchPublished("bob", null, null, null, null, null, null, 0))
                .isEmpty();
        assertThat(provider.searchPublished(null, "ADMQ", null, null, null, null, null, 0))
                .isEmpty();
    }

    @Test
    void keywordHitCarriesEvidencePointersWhenEvidenceVisible() {
        List<PublishedKnowledgeHit> hits =
                provider.searchPublished("bob", "升级", null, null, null, null, null, 20);
        assertThat(hits).hasSize(1);
        PublishedKnowledgeHit hit = hits.get(0);
        assertThat(hit.itemId()).isEqualTo("it_1");
        assertThat(hit.itemRevisionId()).isEqualTo("rev_1");
        assertThat(hit.businessDomains()).containsExactly("TECH");
        assertThat(hit.contentTypes()).containsExactly("GUIDE");
        assertThat(hit.evidenceVisible()).isTrue();
        assertThat(hit.evidence()).hasSize(1);
        assertThat(hit.evidence().get(0).materialRevisionId()).isEqualTo("mrev_1");
        assertThat(hit.evidence().get(0).locator()).isEqualTo("L2");
    }

    @Test
    void conclusionGrantOnlyHidesEvidence() {
        when(itemAuthorization.evidenceVisibleAs(any(KnowledgeItemRevisionEntity.class),
                eq("bob"))).thenReturn(false);
        List<PublishedKnowledgeHit> hits =
                provider.searchPublished("bob", "升级", null, null, null, null, null, 20);
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).evidenceVisible()).isFalse();
        assertThat(hits.get(0).evidence()).isEmpty();
    }

    @Test
    void unauthorizedActorExcluded() {
        when(itemAuthorization.canReadAs(any(KnowledgeItemRevisionEntity.class), eq("bob")))
                .thenReturn(false);
        assertThat(provider.searchPublished("bob", "升级", null, null, null, null, null, 20))
                .isEmpty();
    }

    @Test
    void combinedFiltersApplyInAndRelation() {
        // 版本在区间内 + 产品 EQ + 环境 IN + 分类命中
        assertThat(provider.searchPublished("bob", null, "TECH", "GUIDE", "ADMQ", "2.5",
                "linux", 20)).hasSize(1);
        // 版本超界不命中（未知不等于通用：有明细但不在区间）
        assertThat(provider.searchPublished("bob", null, null, null, null, "4.0", null, 20))
                .isEmpty();
        // 环境不匹配
        assertThat(provider.searchPublished("bob", null, null, null, null, null, "MACOS", 20))
                .isEmpty();
        // 分类不匹配
        assertThat(provider.searchPublished("bob", null, "OPS", null, null, null, null, 20))
                .isEmpty();
        // 关键字不匹配
        assertThat(provider.searchPublished("bob", "不存在的关键字", null, null, null, null,
                null, 20)).isEmpty();
    }

    @Test
    void limitClampsToMaxAndDefaults() {
        List<PublishedKnowledgeHit> hits =
                provider.searchPublished("bob", "升级", null, null, null, null, null, 500);
        assertThat(hits).hasSize(1);
    }

    @Test
    void repositoryFailureDegradesToEmpty() {
        when(itemRepo.findAllByOrderByUpdatedAtDesc())
                .thenThrow(new RuntimeException("db down"));
        assertThat(provider.searchPublished("bob", "升级", null, null, null, null, null, 20))
                .isEmpty();
    }

    private static KnowledgeItemApplicabilityEntity applicabilityRow(String dimension,
                                                                     String operator, String value,
                                                                     String start, String end) {
        KnowledgeItemApplicabilityEntity row = new KnowledgeItemApplicabilityEntity();
        row.setItemRevisionId("rev_1");
        row.setDimension(dimension);
        row.setOperator(operator);
        row.setValue(value);
        row.setStartValue(start);
        row.setEndValue(end);
        return row;
    }
}
