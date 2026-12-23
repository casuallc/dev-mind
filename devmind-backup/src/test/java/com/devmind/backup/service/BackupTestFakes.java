package com.devmind.backup.service;

import com.devmind.backup.entity.BackupConfigEntity;
import com.devmind.backup.entity.BackupRecordEntity;
import com.devmind.backup.repository.BackupConfigRepository;
import com.devmind.backup.repository.BackupRecordRepository;
import org.springframework.core.env.Environment;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单测共享假件：内存版配置/记录仓库（JDK 动态代理，不起 Spring），
 * 同 devmind-session WorkspaceCleanupServiceTest 风格。
 */
final class BackupTestFakes {

    private BackupTestFakes() {
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> iface, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    /** 单行配置仓库。 */
    static final class FakeConfigRepo {
        final Map<Long, BackupConfigEntity> store = new HashMap<>();

        BackupConfigRepository repo() {
            return proxy(BackupConfigRepository.class, (p, m, args) -> switch (m.getName()) {
                case "findById" -> Optional.ofNullable(store.get((Long) args[0]));
                case "save" -> {
                    BackupConfigEntity e = (BackupConfigEntity) args[0];
                    store.put(e.getId(), e);
                    yield e;
                }
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }
    }

    /** 执行记录仓库（save 自动分配 IDENTITY id）。 */
    static final class FakeRecordRepo {
        final Map<Long, BackupRecordEntity> store = new LinkedHashMap<>();
        private final AtomicLong ids = new AtomicLong(1);

        BackupRecordRepository repo() {
            return proxy(BackupRecordRepository.class, (p, m, args) -> switch (m.getName()) {
                case "save" -> {
                    BackupRecordEntity e = (BackupRecordEntity) args[0];
                    if (e.getId() == null) {
                        e.setId(ids.getAndIncrement());
                    }
                    store.put(e.getId(), e);
                    yield e;
                }
                case "findById" -> Optional.ofNullable(store.get((Long) args[0]));
                case "existsByStatus" -> store.values().stream()
                        .anyMatch(r -> args[0].equals(r.getStatus()));
                case "findByStatus" -> store.values().stream()
                        .filter(r -> args[0].equals(r.getStatus())).toList();
                case "findByStatusOrderByFinishedAtDesc" -> store.values().stream()
                        .filter(r -> args[0].equals(r.getStatus()))
                        .sorted(Comparator.comparing(BackupRecordEntity::getFinishedAt,
                                Comparator.nullsLast(Comparator.reverseOrder())))
                        .toList();
                case "findTop1ByStatusOrderByFinishedAtDesc" -> store.values().stream()
                        .filter(r -> args[0].equals(r.getStatus()))
                        .filter(r -> r.getFinishedAt() != null)
                        .max(Comparator.comparing(BackupRecordEntity::getFinishedAt));
                case "findTop1ByStatusOrderByIdDesc" -> store.values().stream()
                        .filter(r -> args[0].equals(r.getStatus()))
                        .max(Comparator.comparing(BackupRecordEntity::getId));
                case "delete" -> {
                    store.remove(((BackupRecordEntity) args[0]).getId());
                    yield null;
                }
                case "findAll" -> new ArrayList<>(store.values());
                default -> throw new UnsupportedOperationException(m.getName());
            });
        }

        BackupRecordEntity newRecord(String status, Instant startedAt) {
            BackupRecordEntity r = new BackupRecordEntity();
            r.setTriggerType(BackupRecordEntity.TRIGGER_MANUAL);
            r.setBackupType(BackupRecordEntity.TYPE_DAILY);
            r.setStatus(status);
            r.setStartedAt(startedAt);
            return r;
        }
    }

    /** getIfAvailable 恒 null 的 ObjectProvider（测试里关掉通知通道）。 */
    @SuppressWarnings("unchecked")
    static <T> org.springframework.beans.factory.ObjectProvider<T> nullProvider() {
        return proxy(org.springframework.beans.factory.ObjectProvider.class, (p, m, args) -> switch (m.getName()) {
            case "getIfAvailable" -> null;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    /** 简易 Environment（getProperty 按 Map 命中，两参版给默认值）。 */
    static Environment env(Map<String, String> props) {
        return proxy(Environment.class, (p, m, args) -> switch (m.getName()) {
            case "getProperty" -> {
                String v = props.get((String) args[0]);
                if (args.length == 2) {
                    yield v != null ? v : args[1];
                }
                yield v;
            }
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }

    /** PG 数据源环境。 */
    static Environment pgEnv(String backupDir) {
        Map<String, String> props = new HashMap<>();
        props.put("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/devmind");
        props.put("spring.datasource.username", "postgres");
        props.put("spring.datasource.password", "secret");
        props.put("devmind.backup.dir", backupDir);
        return env(props);
    }

    static Environment h2Env(String backupDir) {
        Map<String, String> props = new HashMap<>();
        props.put("spring.datasource.url", "jdbc:h2:file:./data/devmind;AUTO_SERVER=TRUE");
        props.put("spring.datasource.username", "sa");
        props.put("spring.datasource.password", "");
        props.put("devmind.backup.dir", backupDir);
        return env(props);
    }
}
