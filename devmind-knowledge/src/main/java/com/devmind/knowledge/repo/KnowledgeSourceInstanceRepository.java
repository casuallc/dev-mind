package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeSourceInstanceEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

public interface KnowledgeSourceInstanceRepository extends JpaRepository<KnowledgeSourceInstanceEntity, String> {
    Optional<KnowledgeSourceInstanceEntity> findByPluginIdAndSourceKey(String pluginId, String sourceKey);

    @Transactional
    @Modifying
    @Query("""
            update KnowledgeSourceInstanceEntity s
            set s.syncCursor = :cursor, s.updatedAt = :now
            where s.id = :id and s.status = 'ACTIVE' and coalesce(s.configVersion, 1) = :configVersion
              and s.syncCursor is not distinct from :expectedCursor
              and s.updatedAt is not distinct from :expectedUpdatedAt
            """)
    int advanceCursor(@Param("id") String id, @Param("configVersion") int configVersion,
                      @Param("expectedCursor") String expectedCursor,
                      @Param("expectedUpdatedAt") Instant expectedUpdatedAt,
                      @Param("cursor") String cursor, @Param("now") Instant now);
}
