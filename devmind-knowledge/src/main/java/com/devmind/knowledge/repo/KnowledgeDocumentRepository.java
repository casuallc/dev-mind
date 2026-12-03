package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeDocument;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface KnowledgeDocumentRepository extends JpaRepository<KnowledgeDocument, Long> {

    /** 列表检索：领域/状态/作者过滤 + 标题/摘要关键字（裸参数空判/concat 参数位 cast 防 PG 推断失败/bytea） */
    @Query("select d from KnowledgeDocument d where (cast(:domainId as long) is null or d.domainId = :domainId)"
            + " and (cast(:status as string) is null or d.status = :status)"
            + " and (cast(:author as string) is null or d.author = :author)"
            + " and (cast(:kw as string) is null or lower(d.title) like concat('%', lower(cast(:kw as string)), '%')"
            + " or lower(d.summary) like concat('%', lower(cast(:kw as string)), '%'))")
    Page<KnowledgeDocument> search(@Param("domainId") Long domainId, @Param("status") String status,
                                   @Param("author") String author, @Param("kw") String keyword,
                                   Pageable pageable);
}
