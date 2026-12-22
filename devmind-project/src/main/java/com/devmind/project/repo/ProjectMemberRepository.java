package com.devmind.project.repo;

import com.devmind.project.model.ProjectMemberEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Set;

public interface ProjectMemberRepository extends JpaRepository<ProjectMemberEntity, Long> {

    boolean existsByProjectIdAndUserId(String projectId, String userId);

    /** CAP-62 FR-02：成员管理（角色变更/移除/转让判定） */
    java.util.Optional<ProjectMemberEntity> findByProjectIdAndUserId(String projectId, String userId);

    List<ProjectMemberEntity> findByProjectId(String projectId);

    void deleteByProjectId(String projectId);

    /** CAP-62 FR-02：用户删除联动——清掉该用户的全部成员行 */
    void deleteByUserId(String userId);

    @Query("select m.projectId from ProjectMemberEntity m where m.userId = :userId")
    Set<String> findProjectIdsByUserId(@Param("userId") String userId);
}
