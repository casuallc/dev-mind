package com.devmind.security.repo;

import com.devmind.security.model.VulnIntelSyncSettingsEntity;
import org.springframework.data.jpa.repository.JpaRepository;

/** CAP-66 FR-10-6：漏洞情报同步界面开关（单行配置）。 */
public interface VulnIntelSyncSettingsRepository
        extends JpaRepository<VulnIntelSyncSettingsEntity, Long> {
}
