package com.devmind.session.repo;

import com.devmind.session.model.SessionEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

public interface SessionRepository extends JpaRepository<SessionEntity, String> {

    List<SessionEntity> findByStatusOrderByCreatedAtDesc(String status);

    /** REQ-23：分页重载（列表页）；原全量方法保留给 finalize/占用预检等内部逻辑 */
    List<SessionEntity> findByStatusOrderByCreatedAtDesc(String status, Pageable pageable);

    /** REQ-23 活跃合并（RUNNING/WAITING_INPUT/WAITING_AUTH 恒在列表结果内） / CAP-110 全局活跃会话页多状态过滤（跨项目，创建时间倒序） */
    List<SessionEntity> findByStatusInOrderByCreatedAtDesc(java.util.Collection<String> statuses);

    List<SessionEntity> findByProjectIdOrderByCreatedAtDesc(String projectId);

    /** REQ-23：分页重载 */
    List<SessionEntity> findByProjectIdOrderByCreatedAtDesc(String projectId, Pageable pageable);

    /** REQ-23：分页重载（项目 + 状态过滤服务端化） */
    List<SessionEntity> findByProjectIdAndStatusOrderByCreatedAtDesc(String projectId, String status, Pageable pageable);

    /**
     * 看板关键字搜索（服务端化：列表 taskSpec/summary 已截断为预览，前端本地搜会漏）。
     * 两个 cast 都是既有红线踩坑的规避：:kw 只在 concat 里出现时不强转 PG 会落成 bytea；
     * taskSpec/summary 是 @Lob CLOB，lower 前必须 cast 成 string（Hibernate 启动期校验）。
     */
    @Query("select s from SessionEntity s where "
            + "(cast(:projectId as string) is null or s.projectId = :projectId) "
            + "and (s.id like concat('%', cast(:kw as string), '%') "
            + "or lower(cast(s.taskSpec as string)) like lower(concat('%', cast(:kw as string), '%')) "
            + "or lower(cast(s.summary as string)) like lower(concat('%', cast(:kw as string), '%'))) "
            + "order by s.createdAt desc")
    List<SessionEntity> search(@Param("projectId") String projectId, @Param("kw") String kw);

    /** REQ-23：分页重载（关键词搜索结果服务端分页，不做活跃合并） */
    @Query("select s from SessionEntity s where "
            + "(cast(:projectId as string) is null or s.projectId = :projectId) "
            + "and (s.id like concat('%', cast(:kw as string), '%') "
            + "or lower(cast(s.taskSpec as string)) like lower(concat('%', cast(:kw as string), '%')) "
            + "or lower(cast(s.summary as string)) like lower(concat('%', cast(:kw as string), '%'))) "
            + "order by s.createdAt desc")
    List<SessionEntity> search(@Param("projectId") String projectId, @Param("kw") String kw, Pageable pageable);

    /** CAP-13：按工作单元聚合会话（需求主线视图） */
    List<SessionEntity> findByWorkItemIdOrderByCreatedAtDesc(String workItemId);

    /** REQ-23：分页重载 */
    List<SessionEntity> findByWorkItemIdOrderByCreatedAtDesc(String workItemId, Pageable pageable);

    /** CAP-13：按需求聚合会话（含分析型会话） */
    List<SessionEntity> findByRequirementIdOrderByCreatedAtDesc(String requirementId);

    /** REQ-23：分页重载 */
    List<SessionEntity> findByRequirementIdOrderByCreatedAtDesc(String requirementId, Pageable pageable);

    /** CAP-27：批量按需求聚合（AI 实际耗时汇总用，避免列表 N+1） */
    List<SessionEntity> findByRequirementIdIn(java.util.Collection<String> requirementIds);

    /** CAP-34 FR-04：hello 对账 DB 兜底——按节点 + 活动状态查存量远程会话（服务端重启后内存 runtime 已丢失） */
    List<SessionEntity> findByAgentNodeIdAndStatusIn(String agentNodeId, java.util.Collection<String> statuses);

    /**
     * CAP-42：固定工作区占用预检——同 (项目, 归属用户) 未收口（OPEN）的会话。
     *
     * <p>CAP-51 起占用判定改为「同需求是否有进行中会话」（按状态，见
     * {@code SessionManagerService.precheckRequirementOccupancy}）——工作区归属粒度从用户改为需求，
     * 同需求多会话共用一棵工作树，按 OPEN 互斥会把「需求内串行复用」也挡掉（FR-03）。
     * 本方法保留为存量语义的查询入口，新逻辑不再调用。</p>
     */
    List<SessionEntity> findByProjectIdAndWorkspaceOwnerAndWorkspaceState(String projectId,
                                                                          String workspaceOwner,
                                                                          String workspaceState);

    /**
     * CAP-114：定时清理候选扫描——指定工作区状态的全部会话（超龄/活跃/scope 过滤在内存做）。
     *
     * <p>CAP-51 keyed 布局下收口（FINALIZED）不再删目录，故候选必须同时覆盖 OPEN 与 FINALIZED
     * （见 {@code WorkspaceCleanupService}）；状态集合由调用方给定，避免把 RELEASED 之类扫进来。</p>
     */
    List<SessionEntity> findByWorkspaceStateInOrderByUpdatedAtAsc(java.util.Collection<String> states);

    /**
     * 用量账本入账：回合 result 的用量累加进会话累计列。
     *
     * <p>用批量 UPDATE 而不是 {@code save(entity)}：入账发生在事件读取线程上，与 onExit/updateStatus
     * 的读-改-写并发时整实体 save 会互踩（丢状态或丢用量）；纯 SQL 累加在 DB 层原子，且会话被并发
     * 删除时命中 0 行自然落空，不会把行 merge 回来（与 chat 侧 updateLiveStatus 同款考量）。</p>
     *
     * @return 受影响行数（0 = 会话已不存在）
     */
    @Transactional
    @Modifying
    @Query("update SessionEntity e set "
            + "e.costUsd = coalesce(e.costUsd, 0) + :cost, "
            + "e.inputTokens = coalesce(e.inputTokens, 0) + :inputTokens, "
            + "e.outputTokens = coalesce(e.outputTokens, 0) + :outputTokens, "
            + "e.cacheReadTokens = coalesce(e.cacheReadTokens, 0) + :cacheReadTokens, "
            + "e.cacheCreationTokens = coalesce(e.cacheCreationTokens, 0) + :cacheCreationTokens, "
            + "e.turnCount = coalesce(e.turnCount, 0) + 1, "
            + "e.updatedAt = :now "
            + "where e.id = :id")
    int addUsage(@Param("id") String id,
                 @Param("cost") double cost,
                 @Param("inputTokens") long inputTokens,
                 @Param("outputTokens") long outputTokens,
                 @Param("cacheReadTokens") long cacheReadTokens,
                 @Param("cacheCreationTokens") long cacheCreationTokens,
                 @Param("now") Instant now);
}
