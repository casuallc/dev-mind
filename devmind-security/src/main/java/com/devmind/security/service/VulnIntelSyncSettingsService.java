package com.devmind.security.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import com.devmind.security.config.SecurityProperties;
import com.devmind.security.dto.VulnIntelSyncSettingsView;
import com.devmind.security.model.VulnIntelSyncSettingsEntity;
import com.devmind.security.repo.VulnIntelSyncSettingsRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Instant;

/**
 * 漏洞情报同步控制面（CAP-66 FR-10-6）：界面「停止/开启同步」设置的读写与即时生效。
 *
 * <p>两层开关，最终生效 = 配置文件 {@code devmind.security.intel-enabled}（离线环境硬关，
 * 优先级最高）AND 界面开关（{@code vuln_intel_sync_settings} 单行配置，重启后保持）。</p>
 *
 * <p>为何要「DB + 内存标志」两层：同步循环每个批次都要判定开关，不能每批查库；
 * 而界面停止必须<b>立即</b>中止正在跑的 EPSS 40 万行流式解析 / NVD 限速回灌，
 * 不能只等下一次 cron。写设置时直接改 {@link VulnIntelService} 的内存标志，
 * 由各批次 {@link VulnIntelService#ensureSyncAllowed()} 协作式退出。</p>
 *
 * <p>启动时经 {@link ApplicationReadyEvent} 把 DB 值灌回内存；GET 视图时也幂等对齐一次，
 * 兜底事件未触发或外部直接改库的场景。无配置行 = 默认开启（沿用配置默认值），不落库。</p>
 */
@Service
public class VulnIntelSyncSettingsService {

    private static final Logger log = LoggerFactory.getLogger(VulnIntelSyncSettingsService.class);
    /** 无配置行时界面开关的默认值：开启（与 {@code intel-enabled} 默认 true 一致） */
    static final boolean DEFAULT_SWITCH_ENABLED = true;

    private final VulnIntelSyncSettingsRepository repo;
    private final SecurityProperties props;
    private final VulnIntelService intelService;

    public VulnIntelSyncSettingsService(VulnIntelSyncSettingsRepository repo,
                                        SecurityProperties props,
                                        VulnIntelService intelService) {
        this.repo = repo;
        this.props = props;
        this.intelService = intelService;
    }

    /** 启动加载：JPA 就绪后把界面开关灌回同步服务内存标志（默认 true）。 */
    @EventListener(ApplicationReadyEvent.class)
    public void applyOnStartup() {
        boolean switchEnabled = readSwitchEnabled();
        intelService.setSyncEnabled(switchEnabled);
        log.info("漏洞情报同步开关启动加载：界面开关={}，配置硬开关 intel-enabled={}，生效={}",
                switchEnabled, props.isIntelEnabled(), switchEnabled && props.isIntelEnabled());
    }

    /** 读设置视图；顺带把内存标志对齐 DB（幂等，GET 频率低）。 */
    public VulnIntelSyncSettingsView view() {
        VulnIntelSyncSettingsEntity e = findRow();
        boolean switchEnabled = e == null || e.getEnabled() == null || e.getEnabled();
        intelService.setSyncEnabled(switchEnabled);
        boolean configEnabled = props.isIntelEnabled();
        return new VulnIntelSyncSettingsView(configEnabled && switchEnabled, configEnabled, switchEnabled,
                e == null ? null : e.getUpdatedAt(), e == null ? null : e.getUpdatedBy());
    }

    /**
     * 停止/开启同步。写库后立即改内存标志，正在跑的批次会在下一个检查点中止。
     *
     * @throws DevMindException 配置硬开关已关闭时试图开启 → 409（离线环境不允许界面放开）
     */
    public VulnIntelSyncSettingsView update(boolean enabled, String actor) {
        if (enabled && !props.isIntelEnabled()) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "情报同步已被配置文件 devmind.security.intel-enabled=false 全局关闭，需先在服务端配置开启，界面无法直接启用");
        }
        VulnIntelSyncSettingsEntity e = repo.findById(VulnIntelSyncSettingsEntity.SINGLETON_ID)
                .orElseGet(VulnIntelSyncSettingsEntity::new);
        e.setEnabled(enabled);
        e.setUpdatedAt(Instant.now());
        e.setUpdatedBy(actor);
        repo.save(e);
        intelService.setSyncEnabled(enabled);
        if (!enabled) {
            log.warn("漏洞情报同步已被 {} 在界面停止：定时/手动同步与按需补拉全部暂停，正在运行的批次将立即中止", actor);
        } else {
            log.info("漏洞情报同步已由 {} 在界面开启", actor);
        }
        boolean configEnabled = props.isIntelEnabled();
        return new VulnIntelSyncSettingsView(configEnabled && enabled, configEnabled, enabled,
                e.getUpdatedAt(), e.getUpdatedBy());
    }

    private boolean readSwitchEnabled() {
        VulnIntelSyncSettingsEntity e = findRow();
        return e == null || e.getEnabled() == null ? DEFAULT_SWITCH_ENABLED : e.getEnabled();
    }

    private VulnIntelSyncSettingsEntity findRow() {
        return repo.findById(VulnIntelSyncSettingsEntity.SINGLETON_ID).orElse(null);
    }
}
