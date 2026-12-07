package com.devmind.knowledge.service;

import com.devmind.knowledge.model.KnowledgeBusinessDomainEntity;
import com.devmind.knowledge.model.KnowledgeContentTypeEntity;
import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import com.devmind.knowledge.repo.KnowledgeBusinessDomainRepository;
import com.devmind.knowledge.repo.KnowledgeContentTypeRepository;
import com.devmind.knowledge.repo.KnowledgeSourceInstanceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * CAP-119 M0：两套分类字典与内置手工来源实例的幂等种子。
 * 分类编码为平台稳定契约，不允许来源插件自行发明；启停由字典状态控制。
 */
@Component
public class KnowledgeCatalogSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeCatalogSeeder.class);

    static final List<String[]> BUSINESS_DOMAINS = List.of(
            new String[]{"PRODUCT", "产品知识"},
            new String[]{"RND", "研发知识"},
            new String[]{"TECH", "基础技术知识"},
            new String[]{"DELIVERY", "实施交付知识"},
            new String[]{"OPS", "运维故障知识"},
            new String[]{"TEST", "测试质量知识"},
            new String[]{"PRESALES", "售前投标知识"},
            new String[]{"INDUSTRY", "项目行业知识"});

    static final List<String[]> CONTENT_TYPES = List.of(
            new String[]{"CONCEPT", "概念原理类"},
            new String[]{"GUIDE", "操作指南类"},
            new String[]{"PARAM", "参数配置类"},
            new String[]{"TROUBLE", "故障案例类"},
            new String[]{"ARCH", "架构方案类"},
            new String[]{"STANDARD", "规范标准类"},
            new String[]{"TEST", "测试验证类"},
            new String[]{"CAPABILITY", "产品能力类"},
            new String[]{"REQUIREMENT", "需求条款类"},
            new String[]{"EXPERIENCE", "经验决策类"},
            new String[]{"REFERENCE", "参考资料类"});

    private final KnowledgeBusinessDomainRepository domains;
    private final KnowledgeContentTypeRepository contentTypes;
    private final KnowledgeSourceInstanceRepository sources;

    public KnowledgeCatalogSeeder(KnowledgeBusinessDomainRepository domains,
                                  KnowledgeContentTypeRepository contentTypes,
                                  KnowledgeSourceInstanceRepository sources) {
        this.domains = domains;
        this.contentTypes = contentTypes;
        this.sources = sources;
    }

    @Override
    public void run(ApplicationArguments args) {
        int i = 0;
        for (String[] row : BUSINESS_DOMAINS) {
            if (!domains.existsById(row[0])) {
                domains.save(new KnowledgeBusinessDomainEntity(row[0], row[1], i));
                log.info("知识分类种子: 业务领域 {} {}", row[0], row[1]);
            }
            i++;
        }
        i = 0;
        for (String[] row : CONTENT_TYPES) {
            if (!contentTypes.existsById(row[0])) {
                contentTypes.save(new KnowledgeContentTypeEntity(row[0], row[1], i));
                log.info("知识分类种子: 内容类型 {} {}", row[0], row[1]);
            }
            i++;
        }
        if (!sources.existsById(KnowledgeSourceInstanceEntity.MANUAL_ID)) {
            KnowledgeSourceInstanceEntity manual = new KnowledgeSourceInstanceEntity();
            manual.setId(KnowledgeSourceInstanceEntity.MANUAL_ID);
            manual.setPluginId("manual");
            manual.setPluginVersion("1");
            manual.setSourceKey("manual");
            manual.setName("手工提交");
            manual.setStatus(KnowledgeSourceInstanceEntity.STATUS_ACTIVE);
            manual.setConfigJson("{}");
            manual.setMaintainer("system");
            manual.setCreatedAt(Instant.now());
            manual.setUpdatedAt(Instant.now());
            sources.save(manual);
            log.info("知识来源种子: 手工提交实例 {}", KnowledgeSourceInstanceEntity.MANUAL_ID);
        }
    }
}
