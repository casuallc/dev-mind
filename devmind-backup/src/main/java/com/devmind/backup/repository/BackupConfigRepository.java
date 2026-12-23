package com.devmind.backup.repository;

import com.devmind.backup.entity.BackupConfigEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/**
 * backup_config 单行配置仓库（id 固定 {@link BackupConfigEntity#SINGLETON_ID}）。
 */
public interface BackupConfigRepository extends JpaRepository<BackupConfigEntity, Long> {
}
