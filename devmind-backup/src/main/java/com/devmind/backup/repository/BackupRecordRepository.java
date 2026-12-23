package com.devmind.backup.repository;

import com.devmind.backup.entity.BackupRecordEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

/**
 * backup_record 执行记录仓库。
 */
public interface BackupRecordRepository extends JpaRepository<BackupRecordEntity, Long> {

    /** 互斥判定：是否存在进行中的备份 */
    boolean existsByStatus(String status);

    /** 最近一次成功（status 接口聚合用） */
    Optional<BackupRecordEntity> findTop1ByStatusOrderByFinishedAtDesc(String status);

    /** 保留策略与月度归档判定用：全部成功记录（新的在前） */
    List<BackupRecordEntity> findByStatusOrderByFinishedAtDesc(String status);

    /** 按状态查记录（RUNNING 残骸清理等） */
    List<BackupRecordEntity> findByStatus(String status);

    /** 进行中记录（status 接口聚合用） */
    Optional<BackupRecordEntity> findTop1ByStatusOrderByIdDesc(String status);

    /** 记录分页（倒序，新的在前） */
    Page<BackupRecordEntity> findAllByOrderByIdDesc(Pageable pageable);
}
