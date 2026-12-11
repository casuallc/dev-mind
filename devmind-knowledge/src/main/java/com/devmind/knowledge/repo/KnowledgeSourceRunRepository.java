package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeSourceRunEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface KnowledgeSourceRunRepository extends JpaRepository<KnowledgeSourceRunEntity, String> {
    List<KnowledgeSourceRunEntity> findBySourceInstanceIdOrderByStartedAtDesc(String sourceInstanceId);
    long countBySourceInstanceIdAndStatus(String sourceInstanceId, String status);
    boolean existsBySourceInstanceIdAndStatus(String sourceInstanceId, String status);

    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("update KnowledgeSourceRunEntity r set r.taskId = :taskId where r.id = :id")
    void setTaskId(@Param("id") String id, @Param("taskId") String taskId);
}
