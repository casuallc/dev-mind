package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * CAP-125：备份产物传输到独立存储（LOCAL_DIR / SSH）。
 *
 * <p>M1（WI-1）先交付 NONE（仅本地）语义：执行器固定经本类，M2（WI-2）在本类补齐
 * LOCAL_DIR/SSH 传输与远端保留，不改执行器主流程。</p>
 */
@Service
public class BackupTransferService {

    private static final Logger log = LoggerFactory.getLogger(BackupTransferService.class);

    /**
     * 备份成功后按目标类型传输。M1：仅支持 NONE（仅本地，transferStatus 保持 NONE）。
     */
    public void transfer(BackupRecordEntity record, BackupConfigEntity config) {
        String targetType = config.getTargetType() == null ? BackupConfigEntity.TARGET_NONE : config.getTargetType();
        if (!BackupConfigEntity.TARGET_NONE.equals(targetType)) {
            log.info("备份传输目标 {} 将在 M2 生效（本次仅本地保留）: record={}", targetType, record.getId());
        }
    }
}
