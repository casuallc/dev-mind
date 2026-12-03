package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeDocument;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, Long> {

    /**
     * 列表检索（可见性过滤版，CAP-117 FR-12）：领域/状态/作者过滤 + 标题/摘要关键字。
     * actor=null = ADMIN 全量可见；否则他人 DRAFT/PENDING_REVIEW 被 SQL 级排除
     *（裸参数空判/concat 参数位 cast 防 PG 推断失败/bytea）。
     */
    @Query("select d from KnowledgeDocument d where (cast(:domainId as long) is null or d.domainId = :domainId)"
            + " and (cast(:status as string) is null or d.status = :status)"
            + " and (cast(:author as string) is null or d.author = :author)"
            + " and (cast(:kw as string) is null or lower(d.title) like concat('%', lower(cast(:kw as string)), '%')"
            + " or lower(d.summary) like concat('%', lower(cast(:kw as string)), '%'))"
            + " and (cast(:actor as string) is null or d.status in ('ACTIVE','DISABLED','ARCHIVED')"
            + " or d.author = :actor)")
    Page<KnowledgeDocument> searchVisible(@Param("domainId") Long domainId, @Param("status") String status,
                                          @Param("author") String author, @Param("kw") String keyword,
                                          @Param("actor") String actor, Pageable pageable);
}
