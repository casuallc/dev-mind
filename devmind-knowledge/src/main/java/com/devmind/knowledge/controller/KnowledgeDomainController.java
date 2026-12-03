package com.devmind.knowledge.controller;

import com.devmind.knowledge.dto.DomainView;
import com.devmind.knowledge.service.KnowledgeDomainService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 知识领域只读端点（CAP-117 FR-02） */
@RestController
@RequestMapping("/api/knowledge/domains")
public class KnowledgeDomainController {

    private final KnowledgeDomainService domainService;

    public KnowledgeDomainController(KnowledgeDomainService domainService) {
        this.domainService = domainService;
    }

    @GetMapping
    public List<DomainView> list() {
        return domainService.list();
    }
}
