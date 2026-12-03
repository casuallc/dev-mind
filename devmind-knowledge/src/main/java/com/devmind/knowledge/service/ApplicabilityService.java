package com.devmind.knowledge.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.knowledge.dto.ApplicabilityRequest;
import com.devmind.knowledge.dto.ApplicabilityView;
import com.devmind.knowledge.model.KnowledgeDocumentRevision;
import com.devmind.knowledge.model.KnowledgeEntity;
import com.devmind.knowledge.model.KnowledgeEntityVersion;
import com.devmind.knowledge.model.KnowledgeRevisionApplicability;
import com.devmind.knowledge.repo.KnowledgeDocumentRevisionRepository;
import com.devmind.knowledge.repo.KnowledgeEntityRepository;
import com.devmind.knowledge.repo.KnowledgeEntityVersionRepository;
import com.devmind.knowledge.repo.KnowledgeRevisionApplicabilityRepository;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 修订适用性服务（CAP-117 FR-08）：SPECIFIED 时明细行全量替换（删旧插新）；
 * GENERAL/UNKNOWN 无明细，切换即清空。version 为空 = 该实体全版本适用。
 */
@Service
public class ApplicabilityService {

    private final KnowledgeDocumentRevisionRepository revisionRepository;
    private final KnowledgeRevisionApplicabilityRepository applicabilityRepository;
    private final KnowledgeEntityRepository entityRepository;
    private final KnowledgeEntityVersionRepository versionRepository;

    public ApplicabilityService(KnowledgeDocumentRevisionRepository revisionRepository,
                                KnowledgeRevisionApplicabilityRepository applicabilityRepository,
                                KnowledgeEntityRepository entityRepository,
                                KnowledgeEntityVersionRepository versionRepository) {
        this.revisionRepository = revisionRepository;
        this.applicabilityRepository = applicabilityRepository;
        this.entityRepository = entityRepository;
        this.versionRepository = versionRepository;
    }

    public ApplicabilityView getApplicability(Long revisionId) {
        KnowledgeDocumentRevision revision = requireRevision(revisionId);
        return new ApplicabilityView(revisionId, revision.getApplicabilityMode(), resolveItems(revisionId));
    }

    /** 设置适用性：mode 非法 → BAD_REQUEST；SPECIFIED 但明细为空 → BAD_REQUEST。
     *  先校验再删旧明细（无事务，校验失败不能把已有行删掉）。 */
    public ApplicabilityView setApplicability(Long revisionId, ApplicabilityRequest request) {
        KnowledgeDocumentRevision revision = requireRevision(revisionId);
        String mode = normalizeMode(request.mode());
        List<KnowledgeRevisionApplicability> prepared = List.of();
        if (KnowledgeDocumentRevision.APP_SPECIFIED.equals(mode)) {
            if (request.items() == null || request.items().isEmpty()) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "SPECIFIED 模式必须至少声明一个适用实体");
            }
            Instant now = Instant.now();
            Set<String> seen = new HashSet<>();
            List<KnowledgeRevisionApplicability> rows = new ArrayList<>();
            for (ApplicabilityRequest.Item item : request.items()) {
                if (item.entityId() == null) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "适用实体 id 不能为空");
                }
                KnowledgeEntity entity = entityRepository.findById(item.entityId())
                        .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                                "实体不存在: " + item.entityId()));
                if (item.versionId() != null) {
                    KnowledgeEntityVersion version = versionRepository.findById(item.versionId())
                            .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND,
                                    "版本不存在: " + item.versionId()));
                    if (!entity.getId().equals(version.getEntityId())) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST,
                                "版本 " + item.versionId() + " 不属于实体 " + entity.getName());
                    }
                }
                String key = item.entityId() + ":" + item.versionId();
                if (!seen.add(key)) {
                    continue;
                }
                KnowledgeRevisionApplicability row = new KnowledgeRevisionApplicability();
                row.setRevisionId(revisionId);
                row.setEntityId(item.entityId());
                row.setVersionId(item.versionId());
                row.setCreatedAt(now);
                rows.add(row);
            }
            prepared = rows;
        }
        applicabilityRepository.deleteByRevisionId(revisionId);
        prepared.forEach(applicabilityRepository::save);
        revision.setApplicabilityMode(mode);
        revisionRepository.save(revision);
        return new ApplicabilityView(revisionId, mode, resolveItems(revisionId));
    }

    private List<ApplicabilityView.Item> resolveItems(Long revisionId) {
        List<KnowledgeRevisionApplicability> rows = applicabilityRepository
                .findByRevisionIdOrderByIdAsc(revisionId);
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, KnowledgeEntity> entities = entityRepository.findAllById(
                rows.stream().map(KnowledgeRevisionApplicability::getEntityId).distinct().toList())
                .stream().collect(Collectors.toMap(KnowledgeEntity::getId, Function.identity()));
        List<Long> versionIds = rows.stream().map(KnowledgeRevisionApplicability::getVersionId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        Map<Long, KnowledgeEntityVersion> versions = versionRepository.findAllById(versionIds)
                .stream().collect(Collectors.toMap(KnowledgeEntityVersion::getId, Function.identity()));
        List<ApplicabilityView.Item> items = new ArrayList<>();
        for (KnowledgeRevisionApplicability row : rows) {
            KnowledgeEntity entity = entities.get(row.getEntityId());
            KnowledgeEntityVersion version = row.getVersionId() == null ? null
                    : versions.get(row.getVersionId());
            items.add(new ApplicabilityView.Item(row.getEntityId(),
                    entity == null ? null : entity.getEntityType(),
                    entity == null ? null : entity.getName(),
                    row.getVersionId(), version == null ? null : version.getVersionLabel()));
        }
        return items;
    }

    private KnowledgeDocumentRevision requireRevision(Long revisionId) {
        return revisionRepository.findById(revisionId)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "修订不存在: " + revisionId));
    }

    private static String normalizeMode(String mode) {
        String m = mode == null ? "" : mode.trim().toUpperCase(Locale.ROOT);
        if (!Set.of(KnowledgeDocumentRevision.APP_GENERAL, KnowledgeDocumentRevision.APP_UNKNOWN,
                KnowledgeDocumentRevision.APP_SPECIFIED).contains(m)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "适用性模式须为 GENERAL/UNKNOWN/SPECIFIED");
        }
        return m;
    }
}
