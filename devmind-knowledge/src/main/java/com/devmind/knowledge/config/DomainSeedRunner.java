package com.devmind.knowledge.config;

import com.devmind.knowledge.model.KnowledgeDomain;
import com.devmind.knowledge.repo.KnowledgeDomainRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/**
 * 八大知识领域种子（CAP-117 FR-02）：按 code 幂等补插，已存在的不覆盖（用户改名保留）。
 */
@Component
@Order(20)
public class DomainSeedRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DomainSeedRunner.class);

    /** code / 名称 / 排序 / 说明（对齐设计方案 §4 八大知识领域） */
    private static final List<String[]> SEEDS = List.of(
            new String[]{"PRODUCT", "产品知识", "10", "自研中间件产品的功能、架构、配置与使用说明"},
            new String[]{"DEV_TECH", "研发知识", "20", "研发规范、技术方案、代码实践与疑难攻坚记录"},
            new String[]{"BASE_TECH", "基础技术", "30", "操作系统、JVM、网络、数据库等通用基础技术"},
            new String[]{"DELIVERY", "实施交付", "40", "部署实施、交付流程、环境适配与升级迁移"},
            new String[]{"OPS_FAULT", "运维与故障", "50", "运维操作、监控告警、故障案例与处置复盘"},
            new String[]{"QA_QUALITY", "测试与质量", "60", "测试方法、质量规范、缺陷案例与回归策略"},
            new String[]{"PRESALES", "售前与投标", "70", "售前方案、招投标材料、竞品对比与案例包装"},
            new String[]{"PROJECT_INDUSTRY", "项目与行业", "80", "客户项目经验、行业知识与解决方案沉淀"}
    );

    private final KnowledgeDomainRepository domainRepository;

    public DomainSeedRunner(KnowledgeDomainRepository domainRepository) {
        this.domainRepository = domainRepository;
    }

    @Override
    public void run(ApplicationArguments args) {
        int created = 0;
        for (String[] seed : SEEDS) {
            String code = seed[0];
            if (domainRepository.findByCode(code).isPresent()) {
                continue;
            }
            KnowledgeDomain d = new KnowledgeDomain();
            d.setCode(code);
            d.setName(seed[1]);
            d.setSortNo(Integer.parseInt(seed[2]));
            d.setDescription(seed[3]);
            d.setCreatedAt(Instant.now());
            domainRepository.save(d);
            created++;
        }
        if (created > 0) {
            log.info("知识领域种子补插 {} 条（共 {} 条预置）", created, SEEDS.size());
        }
    }
}
