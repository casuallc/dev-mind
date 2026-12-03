package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.DomainView;
import com.devmind.knowledge.model.KnowledgeDomain;
import com.devmind.knowledge.repo.KnowledgeDomainRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/** 知识领域只读服务（CAP-117 FR-02）：八大领域为种子数据，M1 不提供写接口。 */
@Service
public class KnowledgeDomainService {

    private final KnowledgeDomainRepository domainRepository;

    public KnowledgeDomainService(KnowledgeDomainRepository domainRepository) {
        this.domainRepository = domainRepository;
    }

    public List<DomainView> list() {
        return domainRepository.findAllByOrderBySortNoAsc().stream().map(DomainView::from).toList();
    }

    public KnowledgeDomain require(Long id) {
        return domainRepository.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "知识领域不存在: " + id));
    }
}
