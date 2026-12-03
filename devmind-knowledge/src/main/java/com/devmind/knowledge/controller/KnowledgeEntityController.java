package com.devmind.knowledge.controller;

import com.devmind.auth.IdentityService;
import com.devmind.knowledge.dto.EntityRequest;
import com.devmind.knowledge.dto.EntityView;
import com.devmind.knowledge.dto.VersionRequest;
import com.devmind.knowledge.dto.VersionView;
import com.devmind.knowledge.service.EntityService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 知识实体与版本端点（CAP-117 FR-03）。写接口权限=admin.knowledge.action.manage-entity（ApiPermissionCatalog 登记）。 */
@RestController
@RequestMapping("/api/knowledge/entities")
public class KnowledgeEntityController {

    private final EntityService entityService;
    private final IdentityService identityService;

    public KnowledgeEntityController(EntityService entityService, IdentityService identityService) {
        this.entityService = entityService;
        this.identityService = identityService;
    }

    @GetMapping
    public List<EntityView> list(@RequestParam(name = "entityType", required = false) String entityType,
                                 @RequestParam(name = "keyword", required = false) String keyword) {
        return entityService.list(entityType, keyword);
    }

    @PostMapping
    public EntityView create(@Valid @RequestBody EntityRequest request) {
        return entityService.create(request, identityService.currentActor());
    }

    @PutMapping("/{id}")
    public EntityView update(@PathVariable("id") Long id, @Valid @RequestBody EntityRequest request) {
        return entityService.update(id, request);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable("id") Long id) {
        entityService.delete(id);
    }

    @GetMapping("/{id}/versions")
    public List<VersionView> listVersions(@PathVariable("id") Long id) {
        return entityService.listVersions(id);
    }

    @PostMapping("/{id}/versions")
    public VersionView createVersion(@PathVariable("id") Long id, @Valid @RequestBody VersionRequest request) {
        return entityService.createVersion(id, request);
    }

    @DeleteMapping("/versions/{versionId}")
    public void deleteVersion(@PathVariable("versionId") Long versionId) {
        entityService.deleteVersion(versionId);
    }
}
