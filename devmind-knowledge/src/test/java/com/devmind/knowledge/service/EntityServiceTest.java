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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** EntityService 单元测试：mock 仓储 + 内存 Map 往返（CAP-117 M1，不加 JPA slice，JPQL 正确性由 E2E 覆盖）。 */
class EntityServiceTest {

    private KnowledgeEntityRepository entityRepo;
    private KnowledgeEntityVersionRepository versionRepo;
    private EntityService service;

    private final AtomicLong entitySeq = new AtomicLong(0);
    private final AtomicLong versionSeq = new AtomicLong(0);
    private final Map<Long, KnowledgeEntity> entities = new HashMap<>();
    private final Map<Long, KnowledgeEntityVersion> versions = new HashMap<>();

    @BeforeEach
    void setUp() {
        entityRepo = mock(KnowledgeEntityRepository.class);
        versionRepo = mock(KnowledgeEntityVersionRepository.class);
        service = new EntityService(entityRepo, versionRepo);

        when(entityRepo.save(any(KnowledgeEntity.class))).thenAnswer(inv -> {
            KnowledgeEntity e = inv.getArgument(0);
            if (e.getId() == null) {
                e.setId(entitySeq.incrementAndGet());
            }
            entities.put(e.getId(), e);
            return e;
        });
        when(entityRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(entities.get(inv.getArgument(0))));
        when(entityRepo.findByEntityTypeAndName(any(String.class), any(String.class)))
                .thenAnswer(inv -> entities.values().stream()
                        .filter(e -> e.getEntityType().equals(inv.getArgument(0))
                                && e.getName().equals(inv.getArgument(1)))
                        .findFirst());
        when(entityRepo.search(any(), any())).thenAnswer(inv -> {
            String type = inv.getArgument(0);
            String kw = inv.getArgument(1);
            return entities.values().stream()
                    .filter(e -> type == null || e.getEntityType().equals(type))
                    .filter(e -> kw == null || containsIgnoreCase(e.getName(), kw)
                            || containsIgnoreCase(e.getCode(), kw)
                            || containsIgnoreCase(e.getDescription(), kw))
                    .sorted(Comparator.comparing(KnowledgeEntity::getEntityType)
                            .thenComparing(KnowledgeEntity::getName))
                    .toList();
        });

        when(versionRepo.save(any(KnowledgeEntityVersion.class))).thenAnswer(inv -> {
            KnowledgeEntityVersion v = inv.getArgument(0);
            if (v.getId() == null) {
                v.setId(versionSeq.incrementAndGet());
            }
            versions.put(v.getId(), v);
            return v;
        });
        when(versionRepo.findById(any(Long.class)))
                .thenAnswer(inv -> Optional.ofNullable(versions.get(inv.getArgument(0))));
        when(versionRepo.findByEntityIdAndVersionLabel(any(Long.class), any(String.class)))
                .thenAnswer(inv -> versions.values().stream()
                        .filter(v -> v.getEntityId().equals(inv.getArgument(0))
                                && v.getVersionLabel().equals(inv.getArgument(1)))
                        .findFirst());
        when(versionRepo.findByEntityIdOrderBySortKeyAsc(any(Long.class)))
                .thenAnswer(inv -> versions.values().stream()
                        .filter(v -> v.getEntityId().equals(inv.getArgument(0)))
                        .sorted(Comparator.comparing(KnowledgeEntityVersion::getSortKey))
                        .toList());
        when(versionRepo.countByEntityId(any(Long.class)))
                .thenAnswer(inv -> versions.values().stream()
                        .filter(v -> v.getEntityId().equals(inv.getArgument(0))).count());
    }

    private static boolean containsIgnoreCase(String field, String kw) {
        return field != null && field.toLowerCase().contains(kw.toLowerCase());
    }

    private EntityRequest request(String type, String name) {
        return new EntityRequest(type, name, null, null);
    }

    @Test
    void createRejectsDuplicateTypeAndName() {
        service.create(request("SOFTWARE", "Kafka"), "tester");
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.create(request("SOFTWARE", "Kafka"), "tester"));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void createAllowsSameNameAcrossDifferentTypes() {
        service.create(request("SOFTWARE", "Apollo"), "tester");
        EntityView view = service.create(request("PRODUCT", "Apollo"), "tester");
        assertEquals("PRODUCT", view.entityType());
        assertEquals("Apollo", view.name());
        assertEquals("tester", view.createdBy());
    }

    @Test
    void updateRejectsRenameCollisionButAllowsSelf() {
        service.create(request("SOFTWARE", "Kafka"), "tester");
        EntityView redis = service.create(request("SOFTWARE", "Redis"), "tester");
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.update(redis.id(), request("SOFTWARE", "Kafka")));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
        EntityView renamed = service.update(redis.id(), new EntityRequest("SOFTWARE", "Redis", "redis", "缓存"));
        assertEquals("redis", renamed.code());
    }

    @Test
    void deleteBlockedWhileVersionsExist() {
        EntityView kafka = service.create(request("SOFTWARE", "Kafka"), "tester");
        service.createVersion(kafka.id(), new VersionRequest("3.9.1", null));
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.delete(kafka.id()));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void versionDuplicateLabelRejected() {
        EntityView kafka = service.create(request("SOFTWARE", "Kafka"), "tester");
        service.createVersion(kafka.id(), new VersionRequest("3.9.1", null));
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.createVersion(kafka.id(), new VersionRequest("3.9.1", null)));
        assertEquals(ErrorCode.CONFLICT, ex.getErrorCode());
    }

    @Test
    void versionsSortByNormalizedSortKey() {
        EntityView kafka = service.create(request("SOFTWARE", "Kafka"), "tester");
        service.createVersion(kafka.id(), new VersionRequest("4.3.1", null));
        service.createVersion(kafka.id(), new VersionRequest("3.9.1", null));
        service.createVersion(kafka.id(), new VersionRequest("3.10.0", null));
        List<VersionView> sorted = service.listVersions(kafka.id());
        assertEquals(List.of("3.9.1", "3.10.0", "4.3.1"),
                sorted.stream().map(VersionView::versionLabel).toList());
    }

    @Test
    void toSortKeyPadsNumericSegmentsAndRanksTextAfterNumbers() {
        assertEquals("000003.000009.000001", EntityService.toSortKey("3.9.1"));
        assertEquals("zv5.000000", EntityService.toSortKey("V5.0"));
        assertTrue(EntityService.toSortKey("3.9.1").compareTo(EntityService.toSortKey("3.10.0")) < 0);
        assertTrue(EntityService.toSortKey("3.9.1").compareTo(EntityService.toSortKey("4.3.1")) < 0);
        assertTrue(EntityService.toSortKey("3.9.1").compareTo(EntityService.toSortKey("beta")) < 0);
    }

    @Test
    void listFiltersByTypeAndKeyword() {
        service.create(request("SOFTWARE", "Kafka"), "tester");
        service.create(request("SOFTWARE", "Redis"), "tester");
        service.create(request("PRODUCT", "Apusic MQ"), "tester");
        List<EntityView> software = service.list("SOFTWARE", null);
        assertEquals(2, software.size());
        List<EntityView> searched = service.list(null, "kafka");
        assertEquals(1, searched.size());
        assertEquals("Kafka", searched.get(0).name());
        DevMindException ex = assertThrows(DevMindException.class, () -> service.list("BAD", null));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
    }

    @Test
    void entityNotFoundThrowsNotFound() {
        DevMindException ex = assertThrows(DevMindException.class,
                () -> service.update(999L, request("SOFTWARE", "Ghost")));
        assertEquals(ErrorCode.NOT_FOUND, ex.getErrorCode());
    }

    @Test
    void entityViewCarriesVersionCount() {
        EntityView kafka = service.create(request("SOFTWARE", "Kafka"), "tester");
        service.createVersion(kafka.id(), new VersionRequest("3.9.1", null));
        service.createVersion(kafka.id(), new VersionRequest("4.3.1", null));
        List<EntityView> views = service.list(null, null);
        assertEquals(1, views.size());
        assertEquals(2, views.get(0).versionCount());
    }
}
