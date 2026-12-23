package com.devmind.backup.controller;

import com.devmind.backup.dto.BackupConfigView;
import com.devmind.backup.dto.BackupRecordView;
import com.devmind.backup.dto.BackupStatusView;
import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import com.devmind.backup.repository.BackupRecordRepository;
import com.devmind.backup.service.BackupConfigService;
import com.devmind.backup.service.BackupExecutionService;
import com.devmind.backup.service.BackupSchedulePolicy;
import com.devmind.common.dto.PageView;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * CAP-125 FR-01/08/09：数据备份 API（/api/backups/**）。
 * GET 全认证可读；PUT/POST 走 ApiPermissionCatalog 的 manage-db-backup 写规则。
 */
@RestController
@RequestMapping("/api/backups")
public class BackupController {

    private static final int MAX_PAGE_SIZE = 200;

    private final BackupConfigService configService;
    private final BackupExecutionService executionService;
    private final BackupRecordRepository recordRepo;

    public BackupController(BackupConfigService configService,
                            BackupExecutionService executionService,
                            BackupRecordRepository recordRepo) {
        this.configService = configService;
        this.executionService = executionService;
        this.recordRepo = recordRepo;
    }

    /** 读配置（无配置行返回默认值，不落库）。 */
    @GetMapping("/config")
    public BackupConfigView getConfig() {
        return configService.getConfig();
    }

    /** 写配置（upsert 单行；范围 + 目标联表校验失败 400）。 */
    @PutMapping("/config")
    public BackupConfigView saveConfig(@RequestBody BackupConfigView req) {
        return configService.saveConfig(req);
    }

    /** 状态聚合：enabled + 是否 PG + 最近成功 + 下次执行 + 超期标记 + 进行中记录。 */
    @GetMapping("/status")
    public BackupStatusView status() {
        BackupConfigEntity config = configService.entityOrDefault();
        boolean enabled = config.getEnabled() == null || config.getEnabled();
        boolean postgresql = configService.postgresDatasource() != null;
        BackupRecordEntity lastSuccess = recordRepo
                .findTop1ByStatusOrderByFinishedAtDesc(BackupRecordEntity.STATUS_SUCCESS).orElse(null);
        int runHour = config.getRunHour() != null ? config.getRunHour() : BackupConfigService.DEFAULT_RUN_HOUR;
        Instant nextRun = enabled && postgresql
                ? BackupSchedulePolicy.nextRunAt(runHour, ZonedDateTime.now(ZoneId.systemDefault())).toInstant()
                : null;
        boolean overdue = enabled && postgresql
                && BackupSchedulePolicy.isOverdue(config.getLastSuccessAt(), Instant.now());
        Long runningId = recordRepo.findTop1ByStatusOrderByIdDesc(BackupRecordEntity.STATUS_RUNNING)
                .map(BackupRecordEntity::getId).orElse(null);
        return new BackupStatusView(enabled, postgresql,
                lastSuccess != null ? lastSuccess.getFinishedAt() : null,
                lastSuccess != null ? lastSuccess.getSizeBytes() : null,
                lastSuccess != null ? lastSuccess.getDurationMs() : null,
                nextRun, overdue, runningId);
    }

    /** 分页记录（时间倒序）。 */
    @GetMapping
    public PageView<BackupRecordView> list(@RequestParam(defaultValue = "0") int page,
                                           @RequestParam(defaultValue = "10") int size) {
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        Page<BackupRecordEntity> p = recordRepo.findAllByOrderByIdDesc(
                PageRequest.of(Math.max(page, 0), safeSize));
        return new PageView<>(p.getContent().stream().map(BackupRecordView::of).toList(),
                p.getTotalElements(), p.getNumber(), p.getSize());
    }

    /** 手动立即备份（无视 enabled/runHour；异步执行立即返回记录；RUNNING 冲突 409）。 */
    @PostMapping("/run")
    public BackupRecordView run() {
        return executionService.triggerManual();
    }

    /** 对已有记录重跑 pg_restore --list 校验（演练抽验用）。 */
    @PostMapping("/{id}/verify")
    public BackupRecordView verify(@PathVariable long id) {
        return executionService.verify(id);
    }

    /** 传输失败重试（异步，返回 PENDING 记录；仅 SUCCESS 且未传输成功可重传）。 */
    @PostMapping("/{id}/transfer")
    public BackupRecordView transfer(@PathVariable long id) {
        return executionService.retryTransfer(id);
    }
}
