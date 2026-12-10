package com.devmind.agent.service;

import com.devmind.agent.config.AgentProperties;
import com.devmind.agent.dto.RunnerPackageView;
import com.devmind.agent.model.RunnerPackageEntity;
import com.devmind.agent.repo.RunnerPackageRepository;
import com.devmind.agent.service.AgentAuditLogService;
import com.devmind.common.exception.DevMindException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** RunnerPackageService：版本提取 / sha256 / 落盘替换 / 非法包拒绝（用内存 stub repo，不拉起 Spring）。 */
class RunnerPackageServiceTest {

    @TempDir
    Path dir;

    private RunnerPackageService service;

    /** 极简内存 repo：按固定槽位 id 存行。 */
    private static class InMemoryRepo {
        private final java.util.Map<Long, RunnerPackageEntity> rows = new ConcurrentHashMap<>();

        RunnerPackageRepository create() {
            RunnerPackageRepository repo = mock(RunnerPackageRepository.class);
            org.mockito.Mockito.when(repo.findById(org.mockito.ArgumentMatchers.anyLong()))
                    .thenAnswer(inv -> Optional.ofNullable(rows.get(inv.getArgument(0))));
            org.mockito.Mockito.when(repo.save(org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(inv -> {
                        RunnerPackageEntity row = inv.getArgument(0);
                        rows.put(row.getId(), row);
                        return row;
                    });
            return repo;
        }
    }

    private InMemoryRepo repo;

    @BeforeEach
    void setUp() {
        repo = new InMemoryRepo();
        AgentProperties props = new AgentProperties();
        props.setRunnerPackageDir(dir.toString());
        service = new RunnerPackageService(repo.create(), props, mock(AgentAuditLogService.class));
    }

    private static byte[] fakeJar(String version, boolean withSelfUpdater) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos)) {
            zip.putNextEntry(new ZipEntry("runner-version.txt"));
            zip.write(version.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            if (withSelfUpdater) {
                zip.putNextEntry(new ZipEntry("com/devmind/agent/runner/SelfUpdater.class"));
                zip.write(new byte[]{(byte) 0xCA, (byte) 0xFE});
                zip.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private static MockMultipartFile jarFile(byte[] bytes) {
        return new MockMultipartFile("file", "devmind-agent-runner.jar", "application/java-archive", bytes);
    }

    private RunnerPackageView upload(String version, String by) throws Exception {
        return service.upload(jarFile(fakeJar(version, true)), by, false);
    }

    @Test
    void uploadExtractsVersionAndSha256AndWritesFile() throws Exception {
        byte[] jar = fakeJar("0.2.0", true);
        RunnerPackageView view = service.upload(jarFile(jar), "admin", false);

        assertEquals("0.2.0", view.version());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar)), view.sha256());
        assertEquals(jar.length, view.sizeBytes());
        assertEquals("admin", view.uploadedBy());
        assertTrue(Files.exists(dir.resolve("runner.jar")));
        assertEquals(jar.length, Files.size(dir.resolve("runner.jar")));
        assertEquals("0.2.0", service.current().version());
    }

    @Test
    void reuploadReplacesInPlace() throws Exception {
        upload("0.1.0", "admin");
        byte[] newer = fakeJar("0.2.0", true);
        RunnerPackageView view = service.upload(jarFile(newer), "bob", false);

        assertEquals(RunnerPackageService.PKG_ID, view.id());
        assertEquals("0.2.0", view.version());
        assertEquals(newer.length, Files.size(dir.resolve("runner.jar")));
    }

    @Test
    void rejectsNonJar() {
        MockMultipartFile txt = new MockMultipartFile("file", "a.txt", "text/plain", "hi".getBytes());
        assertThrows(DevMindException.class, () -> service.upload(txt, "admin", false));
    }

    @Test
    void rejectsJarWithoutVersion() {
        assertThrows(DevMindException.class, () -> service.upload(jarFile(new byte[]{1, 2, 3}), "admin", false));
    }

    @Test
    void rejectsUnfilteredPlaceholderVersion() throws Exception {
        // 未过滤的 @project.version@ 占位（历史 bug 重现防护）
        assertThrows(DevMindException.class,
                () -> service.upload(jarFile(fakeJar("@project.version@", true)), "admin", false));
    }

    @Test
    void rejectsJarWithoutSelfUpdater() throws Exception {
        assertThrows(DevMindException.class, () -> service.upload(jarFile(fakeJar("0.2.0", false)), "admin", false));
    }

    @Test
    void rejectsOlderBuildTimestamp() throws Exception {
        upload("0.1.0-SNAPSHOT-b20260911.1400", "admin");
        DevMindException e = assertThrows(DevMindException.class,
                () -> upload("0.1.0-SNAPSHOT-b20260910.0900", "admin"));
        assertEquals(409, e.getErrorCode().getStatus());
        // 旧构建未落盘覆盖，当前包保持新版本
        assertEquals("0.1.0-SNAPSHOT-b20260911.1400", service.current().version());
    }

    @Test
    void allowsNewerOrEqualBuildTimestamp() throws Exception {
        upload("0.1.0-SNAPSHOT-b20260911.1400", "admin");
        assertEquals("0.1.0-SNAPSHOT-b20260911.1530", upload("0.1.0-SNAPSHOT-b20260911.1530", "admin").version());
        // 同时间戳重传（重复上传同一构建）放行
        assertEquals("0.1.0-SNAPSHOT-b20260911.1530", upload("0.1.0-SNAPSHOT-b20260911.1530", "admin").version());
    }

    @Test
    void forceAllowsDowngrade() throws Exception {
        upload("0.1.0-SNAPSHOT-b20260911.1400", "admin");
        RunnerPackageView view = service.upload(
                jarFile(fakeJar("0.1.0-SNAPSHOT-b20260910.0900", true)), "admin", true);
        assertEquals("0.1.0-SNAPSHOT-b20260910.0900", view.version());
    }

    @Test
    void skipsComparisonWhenTimestampMissing() throws Exception {
        // 历史 dev 构建无构建时间戳：不比对、放行
        upload("dev", "admin");
        assertEquals("0.1.0-SNAPSHOT-b20260911.1400", upload("0.1.0-SNAPSHOT-b20260911.1400", "admin").version());
        assertEquals("dev", upload("dev", "admin").version());
    }

    @Test
    void currentMissingPackageIs404() {
        DevMindException e = assertThrows(DevMindException.class, service::current);
        assertEquals(404, e.getErrorCode().getStatus());
    }

    private static byte[] fakeGoZip(String binaryName, String extraEntry) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bos)) {
            zip.putNextEntry(new ZipEntry(binaryName));
            zip.write(new byte[]{'M', 'Z', 1, 2});
            zip.closeEntry();
            if (extraEntry != null) {
                zip.putNextEntry(new ZipEntry(extraEntry));
                zip.write(1);
                zip.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    private RunnerPackageView uploadGo(String version, String os, String arch, byte[] bytes) throws Exception {
        String filename = "devmind-agent-runner-go-" + version + "-" + os + "-" + arch
                + ("windows".equals(os) ? ".zip" : ".tar.gz");
        return service.upload(new MockMultipartFile("file", filename, "application/octet-stream", bytes),
                "admin", false, "GO");
    }

    @Test
    void goPackagesUseIndependentPlatformSlots() throws Exception {
        RunnerPackageView windows = uploadGo("v0.1.0-go27.20261210", "windows", "amd64",
                fakeGoZip("devmind-agent-runner-go.exe", "README.md"));
        assertEquals(RunnerPackageService.goPackageId("windows", "amd64"), windows.id());
        assertEquals("GO", windows.runnerKind());
        assertEquals("windows", windows.targetOs());
        assertEquals("amd64", windows.targetArch());
        assertTrue(Files.exists(dir.resolve("go/windows-amd64/runner-package.zip")));
        assertEquals(windows.version(), service.current("GO", "windows", "amd64").version());
        assertThrows(DevMindException.class, () -> service.current("GO", "linux", "amd64"));
        assertEquals(404, assertThrows(DevMindException.class,
                () -> service.current("GO", "linux", "amd64")).getErrorCode().getStatus());
    }

    @Test
    void goUploadRejectsWrongArchiveAndTraversal() throws Exception {
        byte[] zip = fakeGoZip("devmind-agent-runner-go.exe", null);
        assertThrows(DevMindException.class,
                () -> uploadGo("v1.20261210", "linux", "amd64", zip));
        assertThrows(DevMindException.class,
                () -> uploadGo("v1.20261210", "windows", "amd64",
                        fakeGoZip("devmind-agent-runner-go", null)));
        assertThrows(DevMindException.class,
                () -> uploadGo("v1.20261210", "windows", "amd64",
                        fakeGoZip("devmind-agent-runner-go.exe", "../escape")));
    }

    @Test
    void goUpgradeSelectionRequiresMatchingNode() throws Exception {
        uploadGo("v0.1.0-go27.20261210", "windows", "amd64",
                fakeGoZip("devmind-agent-runner-go.exe", null));
        com.devmind.agent.model.AgentNodeEntity node = new com.devmind.agent.model.AgentNodeEntity();
        node.setRunnerKind("go");
        node.setRunnerArch("amd64");
        node.setOs("windows / amd64");
        assertTrue(service.currentForNode(node).isPresent());
        node.setRunnerArch("arm64");
        assertTrue(service.currentForNode(node).isEmpty());
        node.setRunnerArch("amd64");
        node.setRunnerKind(null);
        assertTrue(service.currentForNode(node).isEmpty());
    }
}
