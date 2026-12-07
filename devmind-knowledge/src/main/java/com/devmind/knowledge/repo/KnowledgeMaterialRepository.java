package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeMaterialEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeMaterialRepository extends JpaRepository<KnowledgeMaterialEntity, String> {
    Optional<KnowledgeMaterialEntity> findBySourceInstanceIdAndSourceRecordId(String sourceInstanceId, String sourceRecordId);
    long countBySourceInstanceId(String sourceInstanceId);
    List<KnowledgeMaterialEntity> findAllByOrderByUpdatedAtDesc();
    List<KnowledgeMaterialEntity> findByStatusOrderByUpdatedAtDesc(String status);
}
