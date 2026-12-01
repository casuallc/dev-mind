package com.devmind.security.service;

import com.devmind.common.exception.DevMindException;
import com.devmind.security.config.SecurityProperties;
import com.devmind.security.model.VulnIntelSyncSettingsEntity;
import com.devmind.security.repo.VulnIntelRepository;
import com.devmind.security.repo.VulnIntelSyncSettingsRepository;
import com.devmind.security.dto.VulnIntelSyncSettingsView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-66 FR-10-6：界面同步开关的单行配置读写、持久化与「写库即刻改内存标志」。
 * 仓库用 Proxy + 内存 map 模拟，不依赖 Spring / 数据库。
 */
class VulnIntelSyncSettingsServiceTest {

    private final Map<Long, VulnIntelSyncSettingsEntity> store = new HashMap<>();
    private final SecurityProperties props = new SecurityProperties();
    private VulnIntelService intel;
    private VulnIntelSyncSettingsService settings;

    @BeforeEach
    void setUp() {
        VulnIntelSyncSettingsRepository settingsRepo = (VulnIntelSyncSettingsRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{VulnIntelSyncSettingsRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findById" -> Optional.ofNullable(store.get((Long) args[0]));
                    case "save" -> {
                        VulnIntelSyncSettingsEntity e = (VulnIntelSyncSettingsEntity) args[0];
                        store.put(e.getId(), e);
                        yield e;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        // VulnIntelService 只被 settings 调 setSyncEnabled，不触达仓库；给一个不会误用的 stub
        VulnIntelRepository intelRepo = (VulnIntelRepository) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{VulnIntelRepository.class},
                (proxy, method, args) -> {
                    throw new UnsupportedOperationException("本用例不应访问 vuln_intel 仓库: " + method.getName());
                });
        intel = new VulnIntelService(intelRepo, props, JsonMapper.builder().build());
        settings = new VulnIntelSyncSettingsService(settingsRepo, props, intel);
    }

    @Test
    void 无配置行默认开启且GET不落库() {
        VulnIntelSyncSettingsView v = settings.view();

        assertTrue(v.configEnabled());
        assertTrue(v.switchEnabled());
        assertTrue(v.enabled());
        assertNull(v.updatedAt());
        assertNull(v.updatedBy());
        assertTrue(store.isEmpty(), "GET 视图不得自动建行");
    }

    @Test
    void 界面停止落库并立即停用同步服务() {
        VulnIntelSyncSettingsView v = settings.update(false, "admin");

        assertFalse(v.enabled());
        assertFalse(v.switchEnabled());
        assertTrue(v.configEnabled());
        assertEquals("admin", v.updatedBy());
        assertNotNull(v.updatedAt());
        assertFalse(intel.isSyncAllowed(), "停止后内存标志必须立即生效，中止在跑批次");
        assertEquals(1, store.size());
        assertFalse(store.get(VulnIntelSyncSettingsEntity.SINGLETON_ID).getEnabled());
    }

    @Test
    void 停止后可重新开启且回读生效() {
        settings.update(false, "admin");
        VulnIntelSyncSettingsView reopened = settings.update(true, "admin2");

        assertTrue(reopened.enabled());
        assertTrue(intel.isSyncAllowed());
        assertEquals("admin2", reopened.updatedBy());

        VulnIntelSyncSettingsView reread = settings.view();
        assertTrue(reread.switchEnabled(), "重启后回读仍应是开启");
        assertTrue(reread.enabled());
    }

    @Test
    void 配置硬关时禁止界面开启() {
        props.setIntelEnabled(false);
        settings.applyOnStartup();

        assertThrows(DevMindException.class, () -> settings.update(true, "admin"),
                "离线环境配置硬关，界面不得放开同步");
        assertFalse(intel.isSyncAllowed());
        assertTrue(store.isEmpty(), "被拒的请求不得落库");
    }

    @Test
    void 配置硬关时仍可显式停止且回读区分两层开关() {
        props.setIntelEnabled(false);

        VulnIntelSyncSettingsView v = settings.update(false, "ops");

        assertFalse(v.configEnabled());
        assertFalse(v.switchEnabled());
        assertFalse(v.enabled());
        assertFalse(intel.isSyncAllowed());
    }

    @Test
    void 启动加载把已持久化的停止状态灌回内存() {
        settings.update(false, "admin");
        intel.setSyncEnabled(true); // 模拟进程重启后内存标志回到默认 true

        settings.applyOnStartup();

        assertFalse(intel.isSyncAllowed(), "重启后必须保持界面最后一次的停止设置");
        assertFalse(settings.view().enabled());
    }
}
