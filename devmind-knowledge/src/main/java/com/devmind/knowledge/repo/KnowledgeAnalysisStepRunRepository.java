package com.devmind.knowledge.repo;

import com.devmind.knowledge.model.KnowledgeAnalysisStepRunEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;

public interface KnowledgeAnalysisStepRunRepository
        extends JpaRepository<KnowledgeAnalysisStepRunEntity, String> {
    List<KnowledgeAnalysisStepRunEntity> findByRunIdOrderByStepOrderAsc(String runId);
    void deleteByRunId(String runId);

    /** FR-23：指纹复用来源指向待删步骤的执行记录，删除时置空降级为「来源已删除」。 */
    List<KnowledgeAnalysisStepRunEntity> findByReuseSourceStepRunIdIn(
            Collection<String> reuseSourceStepRunIds);

    /** FR-18 跨任务复用：按输入指纹查找最近的成功步骤执行。 */
    List<KnowledgeAnalysisStepRunEntity> findTop5ByInputFingerprintAndStatusOrderByFinishedAtDesc(
            String inputFingerprint, String status);

    /**
     * FR-18 失效原因基线：同一资料修订、同一步骤最近的执行（跨任务），用于对比分项输入；
     * 当前步骤自身排除。
     */
    @Query("select s from KnowledgeAnalysisStepRunEntity s, KnowledgeAnalysisRunEntity r "
            + "where s.runId = r.id and r.revisionId = :revisionId and s.stepKey = :stepKey "
            + "and s.inputFingerprint is not null and s.id <> :stepId "
            + "order by s.finishedAt desc")
    List<KnowledgeAnalysisStepRunEntity> findPriorExecutions(@Param("revisionId") String revisionId,
                                                             @Param("stepKey") String stepKey,
                                                             @Param("stepId") String stepId,
                                                             Pageable pageable);
}
