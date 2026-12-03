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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ApplicabilityService 单元测试：mock 仓储 + 内存 Map 往返（CAP-117 FR-08）。 */
class ApplicabilityServiceTest {

    private KnowledgeDocumentRevisionRepository revisionRepo;
    private KnowledgeRevisionApplicabilityRepository applicabilityRepo;
    private ApplicabilityService service;

    private final AtomicLong rowSeq = new AtomicLong(0);
    private final Map<Long, KnowledgeDocumentRevision> revisions = new HashMap<>();
    private final Map<Long, KnowledgeRevisionApplicability> rows = new HashMap<>();
    private KnowledgeEntity kafka;
    private KnowledgeEntity redis;
    private KnowledgeEntityVersion v391;

    @BeforeEach
    void setUp() {
        revisionRepo = mock(KnowledgeDocumentRevisionRepository.class);
        applicabilityRepo = mock(KnowledgeRevisionApplicabilityRepository.class);
        KnowledgeEntityRepository entityRepo = mock(KnowledgeEntityRepository.class);
        KnowledgeEntityVersionRepository versionRepo = mock(KnowledgeEntityVersionRepository.class);
        service = new ApplicabilityService(revisionRepo, applicabilityRepo, entityRepo, versionRepo);

        kafka = entity(1L, "SOFTWARE", "Kafka");
        redis = entity(2L, "SOFTWARE", "Redis");
        v391 = version(11L, kafka.getId(), "3.9.1");
        KnowledgeEntityVersion redisV7 = version(12L, redis.getId(), "7.0");
        Map<Long, KnowledgeEntity> entities = Map.of(kafka.getId(), kafka, redis.getId(), redis);
        Map<Long, KnowledgeEntityVersion> versions = Map.of(v391.getId(), v391, redisV7.getId(), redisV7);

        when(entityRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(entities.get(inv.getArgument(0))));
        when(entityRepo.findAllById(any())).thenAnswer(inv -> {
            Iterable<Long> ids = inv.getArgument(0);
            return ids == null ? List.of()
                    : java.util.stream.StreamSupport.stream(ids.spliterator(), false)
                            .map(entities::get).filter(java.util.Objects::nonNull).toList();
        });
        when(versionRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(versions.get(inv.getArgument(0))));
        when(versionRepo.findAllById(any())).thenAnswer(inv -> {
            Iterable<Long> ids = inv.getArgument(0);
            return ids == null ? List.of()
                    : java.util.stream.StreamSupport.stream(ids.spliterator(), false)
                            .map(versions::get).filter(java.util.Objects::nonNull).toList();
        });

        when(revisionRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(revisions.get(inv.getArgument(0))));
        when(revisionRepo.save(any(KnowledgeDocumentRevision.class))).thenAnswer(inv -> {
            KnowledgeDocumentRevision r = inv.getArgument(0);
            revisions.put(r.getId(), r);
            return r;
        });
        when(applicabilityRepo.save(any(KnowledgeRevisionApplicability.class))).thenAnswer(inv -> {
            KnowledgeRevisionApplicability row = inv.getArgument(0);
            if (row.getId() == null) {
                row.setId(rowSeq.incrementAndGet());
            }
            rows.put(row.getId(), row);
            return row;
        });
        doAnswer(inv -> {
            Long revisionId = inv.getArgument(0);
            rows.values().removeIf(row -> row.getRevisionId().equals(revisionId));
            return null;
        }).when(applicabilityRepo).deleteByRevisionId(any(Long.class));
        when(applicabilityRepo.findByRevisionIdOrderByIdAsc(any(Long.class)))
                .thenAnswer(inv -> rows.values().stream()
                        .filter(row -> row.getRevisionId().equals(inv.getArgument(0)))
                        .sorted(java.util.Comparator.comparing(KnowledgeRevisionApplicability::getId))
                        .toList());
    }

    private static KnowledgeEntity entity(Long id, String type, String name) {
        KnowledgeEntity e = new KnowledgeEntity();
        e.setId(id);
        e.setEntityType(type);
        e.setName(name);
        return e;
    }

    private static KnowledgeEntityVersion version(Long id, Long entityId, String label) {
        KnowledgeEntityVersion v = new KnowledgeEntityVersion();
        v.setId(id);
        v.setEntityId(entityId);
        v.setVersionLabel(label);
        return v;
    }

    private Long revision() {
        KnowledgeDocumentRevision r = new KnowledgeDocumentRevision();
        r.setId(100L);
        r.setDocumentId(1L);
        r.setRevisionSeq(1);
        r.setApplicabilityMode(KnowledgeDocumentRevision.APP_GENERAL);
        r.setCreatedAt(Instant.now());
        revisions.put(r.getId(), r);
        return r.getId();
    }

    @Test
    void setSpecifiedReplacesRowsAndResolvesNames() {
        Long revisionId = revision();
        ApplicabilityView view = service.setApplicability(revisionId, new ApplicabilityRequest(
                "SPECIFIED", List.of(new ApplicabilityRequest.Item(kafka.getId(), v391.getId()),
                        new ApplicabilityRequest.Item(redis.getId(), null))));
        assertEquals("SPECIFIED", view.mode());
        assertEquals(2, view.items().size());
        assertEquals("Kafka", view.items().get(0).entityName());
        assertEquals("3.9.1", view.items().get(0).versionLabel());
        assertEquals("Redis", view.items().get(1).entityName());
        assertEquals(null, view.items().get(1).versionLabel());
        assertEquals("SPECIFIED", revisions.get(revisionId).getApplicabilityMode());
    }

    @Test
    void switchToGeneralClearsRows() {
        Long revisionId = revision();
        service.setApplicability(revisionId, new ApplicabilityRequest(
                "SPECIFIED", List.of(new ApplicabilityRequest.Item(kafka.getId(), null))));
        ApplicabilityView cleared = service.setApplicability(revisionId,
                new ApplicabilityRequest("GENERAL", null));
        assertEquals("GENERAL", cleared.mode());
        assertEquals(0, cleared.items().size());
    }

    @Test
    void specifiedWithoutItemsRejected() {
        Long revisionId = revision();
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.setApplicability(revisionId,
                        new ApplicabilityRequest("SPECIFIED", List.of())));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void invalidModeRejected() {
        Long revisionId = revision();
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.setApplicability(revisionId, new ApplicabilityRequest("WILD", null)));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void unknownEntityAndVersionRejected() {
        Long revisionId = revision();
        DevMindException ex1 = assertThrows(DevMindException.class,
                () -> service.setApplicability(revisionId, new ApplicabilityRequest(
                        "SPECIFIED", List.of(new ApplicabilityRequest.Item(999L, null)))));
        assertEquals(ErrorCode.NOT_FOUND, ex1.getErrorCode());
        DevMindException ex2 = assertThrows(DevMindException.class,
                () -> service.setApplicability(revisionId, new ApplicabilityRequest(
                        "SPECIFIED", List.of(new ApplicabilityRequest.Item(kafka.getId(), 999L)))));
        assertEquals(ErrorCode.NOT_FOUND, ex2.getErrorCode());
    }

    @Test
    void versionMustBelongToEntity() {
        Long revisionId = revision();
        // Redis 的 7.0 版本（id=12）挂到 Kafka 名下 → 拒绝
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.setApplicability(revisionId, new ApplicabilityRequest(
                        "SPECIFIED", List.of(new ApplicabilityRequest.Item(kafka.getId(), 12L)))));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void duplicateItemsDeduped() {
        Long revisionId = revision();
        ApplicabilityView view = service.setApplicability(revisionId, new ApplicabilityRequest(
                "SPECIFIED", List.of(new ApplicabilityRequest.Item(kafka.getId(), null),
                        new ApplicabilityRequest.Item(kafka.getId(), null))));
        assertEquals(1, view.items().size());
    }

    @Test
    void revisionNotFound() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.getApplicability(999L));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }
}
