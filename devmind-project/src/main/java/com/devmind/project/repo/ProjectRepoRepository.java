package com.devmind.project.repo;

import com.devmind.project.model.ProjectRepoEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ProjectRepoRepository extends JpaRepository<ProjectRepoEntity, Long> {

    List<ProjectRepoEntity> findByProjectIdOrderBySortOrderAscIdAsc(String projectId);

    Optional<ProjectRepoEntity> findByProjectIdAndIsPrimaryTrue(String projectId);

    long countByProjectId(String projectId);

    long countByProjectIdAndPath(String projectId, String path);

    /** CAP-29：全局仓库被多少项目行引用（删除保护 + 状态镜像扇出） */
    long countByGitRepoId(Long gitRepoId);

    /** 使用指定集成实例作克隆凭据的仓库行（连接测试的 git 探测取样本） */
    List<ProjectRepoEntity> findByIntegrationId(Long integrationId);

    List<ProjectRepoEntity> findByGitRepoId(Long gitRepoId);

    void deleteByProjectId(String projectId);
}
