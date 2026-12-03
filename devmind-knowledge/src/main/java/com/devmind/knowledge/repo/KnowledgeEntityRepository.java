package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface KnowledgeEntityRepository extends JpaRepository<KnowledgeEntity, Long> {

    Optional<KnowledgeEntity> findByEntityTypeAndName(String entityType, String name);

    /** 列表检索：类型可选、关键字按名称/短码/描述模糊（keyword 只出现在 concat 参数位时需 cast 防 PG bytea） */
    @Query("select e from KnowledgeEntity e where (:type is null or e.entityType = :type)"
            + " and (:kw is null or lower(e.name) like concat('%', lower(cast(:kw as string)), '%')"
            + " or lower(e.code) like concat('%', lower(cast(:kw as string)), '%')"
            + " or lower(e.description) like concat('%', lower(cast(:kw as string)), '%'))"
            + " order by e.entityType asc, e.name asc")
    List<KnowledgeEntity> search(@Param("type") String entityType, @Param("kw") String keyword);
}
