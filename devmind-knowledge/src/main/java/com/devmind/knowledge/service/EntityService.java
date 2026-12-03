package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.EntityRequest;
import com.devmind.knowledge.dto.EntityView;
import com.devmind.knowledge.dto.VersionRequest;
import com.devmind.knowledge.dto.VersionView;
import com.devmind.knowledge.model.KnowledgeEntity;
import com.devmind.knowledge.model.KnowledgeEntityVersion;
import com.devmind.knowledge.repo.KnowledgeEntityRepository;
import com.devmind.knowledge.repo.KnowledgeEntityVersionRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 知识实体与版本服务（CAP-117 FR-03）：实体/版本唯一性校验、版本 sort_key 归一化。 */
@Service
public class EntityService {

    private final KnowledgeEntityRepository entityRepository;
    private final KnowledgeEntityVersionRepository versionRepository;

    public EntityService(KnowledgeEntityRepository entityRepository,
                         KnowledgeEntityVersionRepository versionRepository) {
        this.entityRepository = entityRepository;
        this.versionRepository = versionRepository;
    }

    public List<EntityView> list(String entityType, String keyword) {
        String type = blankToNull(entityType);
        String kw = blankToNull(keyword);
        if (type != null && !List.of(KnowledgeEntity.TYPE_PRODUCT, KnowledgeEntity.TYPE_SOFTWARE,
                KnowledgeEntity.TYPE_PROJECT).contains(type)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "实体类型须为 PRODUCT/SOFTWARE/PROJECT");
        }
        List<KnowledgeEntity> entities = entityRepository.search(type, kw);
        Map<Long, Integer> versionCounts = new HashMap<>();
        for (KnowledgeEntity e : entities) {
            versionCounts.put(e.getId(), (int) versionRepository.countByEntityId(e.getId()));
        }
        List<EntityView> views = new ArrayList<>();
        for (KnowledgeEntity e : entities) {
            views.add(EntityView.from(e, versionCounts.get(e.getId())));
        }
        return views;
    }

    public EntityView create(EntityRequest request, String actor) {
        ensureUnique(request.entityType(), request.name(), null);
        KnowledgeEntity e = new KnowledgeEntity();
        e.setEntityType(request.entityType());
        e.setName(request.name().trim());
        e.setCode(blankToNull(request.code()));
        e.setDescription(blankToNull(request.description()));
        e.setCreatedBy(actor);
        e.setCreatedAt(Instant.now());
        entityRepository.save(e);
        return EntityView.from(e, 0);
    }

    public EntityView update(Long id, EntityRequest request) {
        KnowledgeEntity e = requireEntity(id);
        ensureUnique(e.getEntityType(), request.name(), id);
        e.setName(request.name().trim());
        e.setCode(blankToNull(request.code()));
        e.setDescription(blankToNull(request.description()));
        entityRepository.save(e);
        return EntityView.from(e, (int) versionRepository.countByEntityId(id));
    }

    public void delete(Long id) {
        KnowledgeEntity e = requireEntity(id);
        if (versionRepository.countByEntityId(id) > 0) {
            throw new DevMindException(ErrorCode.CONFLICT, "实体下存在版本，请先删除全部版本: " + id);
        }
        entityRepository.delete(e);
    }

    public List<VersionView> listVersions(Long entityId) {
        requireEntity(entityId);
        return versionRepository.findByEntityIdOrderBySortKeyAsc(entityId).stream()
                .map(VersionView::from).toList();
    }

    public VersionView createVersion(Long entityId, VersionRequest request) {
        requireEntity(entityId);
        String label = request.versionLabel().trim();
        versionRepository.findByEntityIdAndVersionLabel(entityId, label).ifPresent(v -> {
            throw new DevMindException(ErrorCode.CONFLICT, "版本已存在: " + label);
        });
        KnowledgeEntityVersion v = new KnowledgeEntityVersion();
        v.setEntityId(entityId);
        v.setVersionLabel(label);
        v.setSortKey(toSortKey(label));
        v.setDescription(blankToNull(request.description()));
        v.setCreatedAt(Instant.now());
        versionRepository.save(v);
        return VersionView.from(v);
    }

    public void deleteVersion(Long versionId) {
        KnowledgeEntityVersion v = versionRepository.findById(versionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "版本不存在: " + versionId));
        versionRepository.delete(v);
    }

    public KnowledgeEntity requireEntity(Long id) {
        return entityRepository.findById(id)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "实体不存在: " + id));
    }

    private void ensureUnique(String entityType, String name, Long excludeId) {
        entityRepository.findByEntityTypeAndName(entityType, name.trim()).ifPresent(existing -> {
            if (excludeId == null || !existing.getId().equals(excludeId)) {
                throw new DevMindException(ErrorCode.CONFLICT,
                        "同类型下实体名称已存在: " + name);
            }
        });
    }

    /**
     * 版本号归一化排序键：按 '.'/'-'/'_' 切段，纯数字段左补零到 6 位（可字典序比较），
     * 非数字段加 'z' 前缀小写化（排到纯数字段之后）。如 3.9.1 → 000003.000009.000001。
     */
    public static String toSortKey(String versionLabel) {
        String[] segments = versionLabel.split("[.\\-_]");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.length; i++) {
            if (i > 0) {
                sb.append('.');
            }
            String seg = segments[i];
            if (seg.matches("\\d+")) {
                if (seg.length() > 9) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "版本号数字段过长: " + seg);
                }
                sb.append(String.format("%06d", Integer.parseInt(seg)));
            } else {
                sb.append('z').append(seg.toLowerCase());
            }
        }
        return sb.toString();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
