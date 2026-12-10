package com.devmind.agent.repo;

import com.devmind.agent.model.RunnerPackageEntity;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface RunnerPackageRepository extends JpaRepository<RunnerPackageEntity, Long> {
    Optional<RunnerPackageEntity> findByRunnerKindAndTargetOsAndTargetArch(String runnerKind, String targetOs, String targetArch);
    List<RunnerPackageEntity> findAllByRunnerKindOrderByTargetOsAscTargetArchAsc(String runnerKind);
}
