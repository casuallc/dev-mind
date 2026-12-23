package com.devmind.backup.service;

import com.devmind.backup.dto.BackupConfigView;
import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.common.exception.DevMindException;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CAP-125 FR-01/FR-14：配置默认值（无行不落库）、范围校验、目标联表必填校验；
 * 数据源判定（PG 解析 / 非 PG 置不可用）。
 */
class BackupConfigServiceTest {

    private BackupConfigService newService(BackupTestFakes.FakeConfigRepo configRepo, String url) {
        return new BackupConfigService(configRepo.repo(), BackupTestFakes.env(
                url == null ? Map.of() : Map.of("spring.datasource.url", url)));
    }

    private static BackupConfigView validRequest() {
        return new BackupConfigView(true, 3, 14, 6, null, false,
                BackupConfigEntity.TARGET_NONE, null, null, 22, null, null, null, null);
    }

    @Test
    void getConfigReturnsDefaultsWithoutPersisting() {
        BackupTestFakes.FakeConfigRepo repo = new BackupTestFakes.FakeConfigRepo();
        BackupConfigView v = newService(repo, null).getConfig();
        assertTrue(v.enabled());
        assertEquals(3, v.runHour());
        assertEquals(14, v.retentionDays());
        assertEquals(6, v.archiveMonths());
        assertEquals(BackupConfigEntity.TARGET_NONE, v.targetType());
        assertEquals(22, v.sshPort());
        assertFalse(v.verifyRestore());
        assertTrue(repo.store.isEmpty()); // GET 不落库，PUT 才建行
    }

    @Test
    void saveConfigUpsertsSingletonRow() {
        BackupTestFakes.FakeConfigRepo repo = new BackupTestFakes.FakeConfigRepo();
        BackupConfigService service = newService(repo, null);
        BackupConfigView saved = service.saveConfig(validRequest());
        assertEquals(3, saved.runHour());
        assertEquals(1, repo.store.size());
        assertNotNull(repo.store.get(BackupConfigEntity.SINGLETON_ID).getUpdatedAt());
        // 再写一次仍单行
        service.saveConfig(new BackupConfigView(false, 5, 30, 12, "/usr/pgsql/bin", true,
                BackupConfigEntity.TARGET_NONE, null, null, null, null, null, null, null));
        assertEquals(1, repo.store.size());
        BackupConfigView v = service.getConfig();
        assertFalse(v.enabled());
        assertEquals(5, v.runHour());
        assertEquals(30, v.retentionDays());
        assertEquals(12, v.archiveMonths());
        assertTrue(v.verifyRestore());
    }

    @Test
    void saveConfigValidatesRanges() {
        BackupConfigService service = newService(new BackupTestFakes.FakeConfigRepo(), null);
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), 24, null, null, null, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), -1, null, null, null, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, 0, null, null, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, 366, null, null, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, 61, null, null, null, null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, -1, null, null, null, null, null)));
    }

    @Test
    void saveConfigValidatesTargetType() {
        BackupConfigService service = newService(new BackupTestFakes.FakeConfigRepo(), null);
        // 未知目标类型
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "S3", null, null, null, null)));
        // LOCAL_DIR 缺目标目录
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "LOCAL_DIR", null, null, null, null)));
        // LOCAL_DIR 有目录 → 通过
        BackupConfigView ok = service.saveConfig(
                with(validRequest(), null, null, null, "LOCAL_DIR", "/mnt/nas/backups", null, null, null));
        assertEquals("LOCAL_DIR", ok.targetType());
        assertEquals("/mnt/nas/backups", ok.targetDir());
    }

    @Test
    void saveConfigValidatesSshRequirements() {
        BackupConfigService service = newService(new BackupTestFakes.FakeConfigRepo(), null);
        // SSH 缺 host/user/dir 任一项均 400
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/backups", null, "devmind", null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/backups", "10.0.0.2", null, null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", null, "10.0.0.2", "devmind", null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                new BackupConfigView(true, 3, 14, 6, null, false, "SSH", "/data/backups",
                        "10.0.0.2", 70000, "devmind", null, null, null)));
        BackupConfigView ok = service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/backups", "10.0.0.2", "devmind", 30022));
        assertEquals("SSH", ok.targetType());
        assertEquals(30022, ok.sshPort());
    }

    @Test
    void saveConfigRejectsShellUnsafeSshFields() {
        BackupConfigService service = newService(new BackupTestFakes.FakeConfigRepo(), null);
        // 空白 / 引号 / 元字符：这些值要拼进 ssh/scp 远端命令，防注入
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/my backups", "10.0.0.2", "devmind", null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/backups", "10.0.0.2'; rm -rf /; '", "devmind", null)));
        assertThrows(DevMindException.class, () -> service.saveConfig(
                with(validRequest(), null, null, null, "SSH", "/data/backups", "10.0.0.2", "dev;mind", null)));
    }

    @Test
    void postgresDatasourceParsing() {
        // 标准 PG URL（带参数/显式端口）
        PgDumpRunner.PgDatasource ds = PgDumpRunner.PgDatasource.parse(
                "jdbc:postgresql://db.internal:5433/devmind?sslmode=disable", "devmind", "pw");
        assertNotNull(ds);
        assertEquals("db.internal", ds.host());
        assertEquals(5433, ds.port());
        assertEquals("devmind", ds.database());
        // 默认端口
        assertEquals(5432, PgDumpRunner.PgDatasource.parse(
                "jdbc:postgresql://db/devmind", "u", "p").port());
        // H2 / MySQL / 缺库名 / 空 → 非 PG
        assertNull(PgDumpRunner.PgDatasource.parse("jdbc:h2:file:./data/devmind;AUTO_SERVER=TRUE", "sa", ""));
        assertNull(PgDumpRunner.PgDatasource.parse("jdbc:mysql://h:3306/devmind", "u", "p"));
        assertNull(PgDumpRunner.PgDatasource.parse("jdbc:postgresql://h", "u", "p"));
        assertNull(PgDumpRunner.PgDatasource.parse(null, "u", "p"));
    }

    @Test
    void nonPostgresDatasourceIsUnavailable() {
        BackupConfigService service = newService(new BackupTestFakes.FakeConfigRepo(),
                "jdbc:h2:file:./data/devmind;AUTO_SERVER=TRUE");
        assertNull(service.postgresDatasource());
    }

    /** 按需替换个别字段构造请求。 */
    private static BackupConfigView with(BackupConfigView base, Integer runHour, Integer retentionDays,
                                         Integer archiveMonths, String targetType, String targetDir,
                                         String sshHost, String sshUser, Integer sshPort) {
        return new BackupConfigView(base.enabled(),
                runHour != null ? runHour : base.runHour(),
                retentionDays != null ? retentionDays : base.retentionDays(),
                archiveMonths != null ? archiveMonths : base.archiveMonths(),
                base.pgDumpPath(), base.verifyRestore(),
                targetType != null ? targetType : base.targetType(),
                targetDir != null ? targetDir : base.targetDir(),
                sshHost != null ? sshHost : base.sshHost(),
                sshPort != null ? sshPort : base.sshPort(),
                sshUser != null ? sshUser : base.sshUser(),
                null, null, null);
    }
}
