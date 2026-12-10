package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeSubmissionEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface KnowledgeSubmissionRepository extends JpaRepository<KnowledgeSubmissionEntity, String> {
    Optional<KnowledgeSubmissionEntity> findBySourceInstanceIdAndSubmissionKey(String sourceInstanceId, String submissionKey);
    List<KnowledgeSubmissionEntity> findAllByOrderByReceivedAtDesc();
    List<KnowledgeSubmissionEntity> findByStatusOrderByReceivedAtDesc(String status);
    void deleteByMaterialId(String materialId);
}
