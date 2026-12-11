package com.devmind.agent.service;

import com.devmind.agent.config.AgentProperties;
import com.devmind.agent.dto.RunnerPackageView;
import com.devmind.agent.model.AgentAuditLogEntity;
import com.devmind.agent.model.AgentNodeEntity;
import com.devmind.agent.model.RunnerPackageEntity;
import com.devmind.agent.repo.RunnerPackageRepository;
import com.devmind.common.exception.DevMindException;
import com.devmind.common.exception.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** CAP-21 Java 单包（仅历史兼容）+ CAP-121 Go 六平台槽位托管。 */
@Service
public class RunnerPackageService {

    private static final Logger log = LoggerFactory.getLogger(RunnerPackageService.class);

    public static final long PKG_ID = 1L;
    public static final String JAVA = "JAVA";
    public static final String GO = "GO";
    static final String JAR_NAME = "runner.jar";
    static final String VERSION_ENTRY = "runner-version.txt";
    static final String SELF_UPDATER_ENTRY = "com/devmind/agent/runner/SelfUpdater.class";

    private static final Pattern BUILD_STAMP = Pattern.compile("-b(\\d{8}\\.\\d{4})$");
    private static final Pattern GO_BUILD_STAMP = Pattern.compile("(?:^|[.-])(\\d{8})(?:\\.(\\d{4}))?$");
    private static final Pattern GO_ARCHIVE = Pattern.compile(
            "^devmind-agent-runner-go-([A-Za-z0-9][A-Za-z0-9._+-]{0,63})-"
                    + "(windows|linux|darwin)-(amd64|arm64)(\\.zip|\\.tar\\.gz)$");
    private static final Pattern GO_BUNDLE = Pattern.compile(
            "^devmind-agent-runner-go-([A-Za-z0-9][A-Za-z0-9._+-]{0,63})-all\\.zip$");
    private static final Pattern GO_SUM_LINE = Pattern.compile("^([0-9a-fA-F]{64})  (.+)$");
    private static final List<String> GO_PLATFORMS = List.of(
            "windows/amd64", "windows/arm64", "linux/amd64", "linux/arm64", "darwin/amd64", "darwin/arm64");
    private static final int MAX_GO_BUNDLE_BYTES = 512 * 1024 * 1024;
    private static final int MAX_GO_ARCHIVE_BYTES = 128 * 1024 * 1024;
    private static final int MAX_GO_SUMS_BYTES = 64 * 1024;

    private final RunnerPackageRepository repo;
    private final AgentProperties props;
    private final AgentAuditLogService auditLogService;

    public RunnerPackageService(RunnerPackageRepository repo, AgentProperties props,
                                AgentAuditLogService auditLogService) {
        this.repo = repo;
        this.props = props;
        this.auditLogService = auditLogService;
    }

    /** 历史 Java 上传入口，行为不变。 */
    public synchronized RunnerPackageView upload(MultipartFile file, String uploadedBy,
                                                 boolean force) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "上传文件为空");
        }
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        if (!filename.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "仅支持 .jar 文件: " + filename);
        }
        byte[] bytes = file.getBytes();
        String version = inspectJar(bytes);
        rejectIfOlderBuild(version, force, currentOpt());
        RunnerPackageEntity e = repo.findById(PKG_ID).orElseGet(RunnerPackageEntity::new);
        e.setId(PKG_ID);
        e.setRunnerKind(null);
        e.setTargetOs(null);
        e.setTargetArch(null);
        fillMetadata(e, version, filename, bytes, uploadedBy);
        atomicWrite(packageDir().resolve(JAR_NAME), bytes);
        return saveAndAudit(e, filename, bytes.length, uploadedBy, force);
    }

    /** CAP-121：上传一个 Go 平台槽；版本/OS/架构只信规范发布文件名，并核对归档内容。 */
    public synchronized RunnerPackageView upload(MultipartFile file, String uploadedBy, boolean force,
                                                 String type) throws IOException {
        if (!isGo(type)) {
            return upload(file, uploadedBy, force);
        }
        if (file == null || file.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "上传文件为空");
        }
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        byte[] bytes = file.getBytes();
        GoPackageSpec spec = inspectGoPackage(filename, bytes);
        long id = goPackageId(spec.os(), spec.arch());
        rejectIfOlderBuild(spec.version(), force, currentOpt(GO, spec.os(), spec.arch()));
        RunnerPackageEntity e = repo.findById(id).orElseGet(RunnerPackageEntity::new);
        e.setId(id);
        e.setRunnerKind(GO);
        e.setTargetOs(spec.os());
        e.setTargetArch(spec.arch());
        fillMetadata(e, spec.version(), filename, bytes, uploadedBy);
        atomicWrite(packagePath(e), bytes);
        return saveAndAudit(e, filename, bytes.length, uploadedBy, force);
    }

    /** CAP-121：上传 package-runner 生成的 all.zip，一次更新六个 Go 平台槽。 */
    public synchronized List<RunnerPackageView> uploadGoBundle(MultipartFile file, String uploadedBy,
                                                               boolean force) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "上传文件为空");
        }
        String filename = file.getOriginalFilename() == null ? "" : file.getOriginalFilename();
        if (!isGoBundle(filename)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "Go 汇总包文件名须为 devmind-agent-runner-go-<version>-all.zip");
        }
        List<GoBundleEntry> entries = inspectGoBundle(filename, file.getBytes());
        // 所有槽位先完成归档、清单和防倒退检查，避免可预见的校验失败造成部分更新。
        for (GoBundleEntry item : entries) {
            rejectIfOlderBuild(item.spec().version(), force,
                    currentOpt(GO, item.spec().os(), item.spec().arch()));
        }
        List<RunnerPackageView> updated = new ArrayList<>(entries.size());
        for (GoBundleEntry item : entries) {
            GoPackageSpec spec = item.spec();
            long id = goPackageId(spec.os(), spec.arch());
            RunnerPackageEntity e = repo.findById(id).orElseGet(RunnerPackageEntity::new);
            e.setId(id);
            e.setRunnerKind(GO);
            e.setTargetOs(spec.os());
            e.setTargetArch(spec.arch());
            fillMetadata(e, spec.version(), item.filename(), item.bytes(), uploadedBy);
            atomicWrite(packagePath(e), item.bytes());
            updated.add(saveAndAudit(e, filename + " → " + item.filename(), item.bytes().length, uploadedBy, force));
        }
        return List.copyOf(updated);
    }

    private static List<GoBundleEntry> inspectGoBundle(String filename, byte[] bytes) {
        if (bytes.length > MAX_GO_BUNDLE_BYTES) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包不能超过 512 MiB");
        }
        Matcher bundleMatcher = GO_BUNDLE.matcher(filename);
        if (!bundleMatcher.matches()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "非法 Go 汇总包文件名");
        }
        String version = bundleMatcher.group(1);
        String sumFilename = "SHA256SUMS-" + version + ".txt";
        Map<String, GoBundleEntry> packages = new LinkedHashMap<>();
        byte[] manifest = null;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String name = entry.getName();
                validateArchivePath(name);
                if (entry.isDirectory() || name.contains("/") || name.contains("\\")) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包只允许根目录文件: " + name);
                }
                if (sumFilename.equals(name)) {
                    if (manifest != null) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包包含重复 SHA-256 清单");
                    }
                    manifest = readBounded(zip, MAX_GO_SUMS_BYTES, "SHA-256 清单");
                    continue;
                }
                if (!GO_ARCHIVE.matcher(name).matches()) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包包含未知文件: " + name);
                }
                byte[] archive = readBounded(zip, MAX_GO_ARCHIVE_BYTES, name);
                GoPackageSpec spec = inspectGoPackage(name, archive);
                if (!version.equals(spec.version())) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST,
                            "Go 汇总包内版本不一致: " + name + "，应为 " + version);
                }
                if (packages.putIfAbsent(spec.platform(), new GoBundleEntry(spec, name, archive)) != null) {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包包含重复平台槽位: " + spec.platform());
                }
            }
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不是合法的 Go 汇总 zip 包: " + e.getMessage());
        }
        if (manifest == null) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包缺少 " + sumFilename);
        }
        if (packages.size() != GO_PLATFORMS.size()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "Go 汇总包必须完整包含六个平台包，当前只有 " + packages.size() + " 个");
        }
        verifyGoBundleManifest(manifest, packages);
        List<GoBundleEntry> ordered = new ArrayList<>(GO_PLATFORMS.size());
        for (String platform : GO_PLATFORMS) {
            GoBundleEntry item = packages.get(platform);
            if (item == null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包缺少平台槽位: " + platform);
            }
            ordered.add(item);
        }
        return List.copyOf(ordered);
    }

    private static byte[] readBounded(InputStream input, int limit, String name) throws IOException {
        byte[] bytes = input.readNBytes(limit + 1);
        if (bytes.length > limit) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, name + " 超过大小限制");
        }
        return bytes;
    }

    private static void verifyGoBundleManifest(byte[] manifest, Map<String, GoBundleEntry> packages) {
        Map<String, String> sums = new LinkedHashMap<>();
        for (String line : new String(manifest, StandardCharsets.UTF_8).split("\\R")) {
            if (line.isBlank()) {
                continue;
            }
            Matcher matcher = GO_SUM_LINE.matcher(line);
            if (!matcher.matches() || sums.putIfAbsent(matcher.group(2), matcher.group(1)) != null) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包 SHA-256 清单格式错误或包含重复项");
            }
        }
        for (GoBundleEntry item : packages.values()) {
            String expected = sums.remove(item.filename());
            if (expected == null || !expected.equalsIgnoreCase(sha256Hex(item.bytes()))) {
                throw new DevMindException(ErrorCode.BAD_REQUEST,
                        "Go 汇总包 SHA-256 校验失败: " + item.filename());
            }
        }
        if (!sums.isEmpty()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 汇总包 SHA-256 清单包含未知文件");
        }
    }
    private RunnerPackageView saveAndAudit(RunnerPackageEntity e, String filename, int size,
                                           String uploadedBy, boolean force) {
        log.info("runner 包已更新: kind={} target={}/{} version={} size={} by={}",
                e.getRunnerKind(), e.getTargetOs(), e.getTargetArch(), e.getVersion(), size, uploadedBy);
        auditLogService.record(AgentAuditLogService.Entry.of(AgentAuditLogEntity.CAT_PACKAGE, "UPLOAD")
                .actor(uploadedBy).target(e.getVersion()).result(AgentAuditLogEntity.RESULT_OK)
                .bytes(size, 0)
                .detail(e.getRunnerKind() + " " + filename + (force ? "（force 降级放行）" : "")));
        return RunnerPackageView.from(repo.save(e));
    }

    private static void fillMetadata(RunnerPackageEntity e, String version, String filename,
                                     byte[] bytes, String uploadedBy) {
        e.setVersion(version);
        e.setSha256(sha256Hex(bytes));
        e.setSizeBytes(bytes.length);
        e.setOriginalFilename(filename);
        e.setUploadedAt(Instant.now());
        e.setUploadedBy(uploadedBy);
    }

    public RunnerPackageView current() {
        return RunnerPackageView.from(currentOpt()
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "尚未上传 runner 包")));
    }

    public RunnerPackageView current(String type, String os, String arch) {
        if (!isGo(type)) {
            return current();
        }
        return RunnerPackageView.from(currentOpt(GO, os, arch)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "该 OS/架构尚未上传 Go runner 包")));
    }

    public Optional<RunnerPackageEntity> currentOpt() {
        return repo.findById(PKG_ID).filter(this::fileExists);
    }

    public Optional<RunnerPackageEntity> currentOpt(String type, String os, String arch) {
        if (!isGo(type)) {
            return currentOpt();
        }
        String normalizedOs = normalizeOs(os);
        String normalizedArch = normalizeArch(arch);
        return repo.findById(goPackageId(normalizedOs, normalizedArch)).filter(this::fileExists);
    }

    /** 节点升级的唯一选包入口：只允许已显式识别为 Go 的节点。 */
    public Optional<RunnerPackageEntity> currentForNode(AgentNodeEntity node) {
        if (node.getRunnerKind() == null || !GO.equalsIgnoreCase(node.getRunnerKind())) {
            return Optional.empty();
        }
        return currentOpt(GO, nodeOs(node), node.getRunnerArch());
    }

    public List<RunnerPackageView> list(String type) {
        if (!isGo(type)) {
            return currentOpt().map(e -> List.of(RunnerPackageView.from(e))).orElseGet(List::of);
        }
        return repo.findAllByRunnerKindOrderByTargetOsAscTargetArchAsc(GO).stream()
                .filter(this::fileExists).map(RunnerPackageView::from).toList();
    }

    public Resource openForDownload() {
        return open(packageDirQuietly().resolve(JAR_NAME));
    }

    public Resource openForDownload(String type, String os, String arch) {
        if (!isGo(type)) {
            return openForDownload();
        }
        RunnerPackageEntity e = currentOpt(type, os, arch)
                .orElseThrow(() -> new DevMindException(ErrorCode.NOT_FOUND, "该 OS/架构尚未上传 Go runner 包"));
        return open(packagePath(e));
    }

    private static Resource open(Path path) {
        if (!Files.exists(path)) {
            throw new DevMindException(ErrorCode.NOT_FOUND, "runner 包文件缺失，请重新上传");
        }
        return new FileSystemResource(path);
    }

    private boolean fileExists(RunnerPackageEntity e) {
        return Files.exists(GO.equals(e.getRunnerKind()) ? packagePath(e) : packageDirQuietly().resolve(JAR_NAME));
    }

    private Path packagePath(RunnerPackageEntity e) {
        String extension = "windows".equals(e.getTargetOs()) ? ".zip" : ".tar.gz";
        return packageDirQuietly().resolve("go")
                .resolve(e.getTargetOs() + "-" + e.getTargetArch()).resolve("runner-package" + extension);
    }

    private Path packageDir() {
        try {
            return Files.createDirectories(Path.of(props.getRunnerPackageDir()));
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.INTERNAL, "创建 runner 包目录失败: " + e.getMessage());
        }
    }

    private Path packageDirQuietly() {
        return Path.of(props.getRunnerPackageDir());
    }

    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Files.createDirectories(target.getParent());
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean isGo(String type) {
        return type != null && GO.equalsIgnoreCase(type.strip());
    }

    public static boolean isGoBundle(String filename) {
        return filename != null && GO_BUNDLE.matcher(filename).matches();
    }

    public static String nodeOs(AgentNodeEntity node) {
        if (node.getOs() == null) {
            return "";
        }
        String value = node.getOs().strip().toLowerCase(Locale.ROOT);
        for (String os : List.of("windows", "linux", "darwin")) {
            if (value.equals(os) || value.startsWith(os + " ") || value.startsWith(os + "/")) {
                return os;
            }
        }
        return "";
    }

    private static String normalizeOs(String os) {
        String value = os == null ? "" : os.strip().toLowerCase(Locale.ROOT);
        if (!List.of("windows", "linux", "darwin").contains(value)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "os 仅支持 windows/linux/darwin");
        }
        return value;
    }

    private static String normalizeArch(String arch) {
        String value = arch == null ? "" : arch.strip().toLowerCase(Locale.ROOT);
        if (!List.of("amd64", "arm64").contains(value)) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "arch 仅支持 amd64/arm64");
        }
        return value;
    }

    /** Go 槽位使用独立保留 id；id=1 永远属于历史 Java 包。 */
    public static long goPackageId(String os, String arch) {
        String normalizedOs = normalizeOs(os);
        String normalizedArch = normalizeArch(arch);
        int osOffset = switch (normalizedOs) {
            case "windows" -> 0;
            case "linux" -> 2;
            case "darwin" -> 4;
            default -> throw new IllegalArgumentException(normalizedOs);
        };
        return 1001L + osOffset + ("arm64".equals(normalizedArch) ? 1 : 0);
    }

    private static void rejectIfOlderBuild(String newVersion, boolean force,
                                           Optional<RunnerPackageEntity> current) {
        if (force || current.isEmpty()) {
            return;
        }
        String curVersion = current.get().getVersion();
        String curStamp = buildStamp(curVersion);
        String newStamp = buildStamp(newVersion);
        if (curStamp == null || newStamp == null) {
            log.warn("runner 包版本无构建时间戳，跳过防倒退比对: current={} new={}", curVersion, newVersion);
            return;
        }
        if (newStamp.compareTo(curStamp) < 0) {
            throw new DevMindException(ErrorCode.CONFLICT,
                    "上传包 " + newVersion + " 早于当前托管包 " + curVersion + "，已拒收（旧构建会覆盖新构建）");
        }
    }

    private static String buildStamp(String version) {
        if (version == null) {
            return null;
        }
        Matcher maven = BUILD_STAMP.matcher(version.strip());
        if (maven.find()) {
            return maven.group(1);
        }
        Matcher go = GO_BUILD_STAMP.matcher(version.strip());
        return go.find() ? go.group(1) + "." + (go.group(2) == null ? "0000" : go.group(2)) : null;
    }

    private static String inspectJar(byte[] bytes) {
        String version = null;
        boolean hasSelfUpdater = false;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (VERSION_ENTRY.equals(entry.getName())) {
                    version = new String(zip.readAllBytes(), StandardCharsets.UTF_8).strip();
                } else if (SELF_UPDATER_ENTRY.equals(entry.getName())) {
                    hasSelfUpdater = true;
                }
            }
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不是合法的 jar 包: " + e.getMessage());
        }
        if (version == null || version.isBlank() || version.startsWith("@")) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "包内缺少有效的 runner-version.txt（疑似未过滤占位符），非 devmind-agent-runner 构建产物");
        }
        if (!hasSelfUpdater) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "包内缺少 SelfUpdater（无自升级能力的老版本），请用最新构建的 devmind-agent-runner.jar");
        }
        return version;
    }

    private record GoPackageSpec(String version, String os, String arch) {
        String binaryName() {
            return "devmind-agent-runner-go" + ("windows".equals(os) ? ".exe" : "");
        }

        String platform() {
            return os + "/" + arch;
        }
    }

    private record GoBundleEntry(GoPackageSpec spec, String filename, byte[] bytes) {
    }

    private static GoPackageSpec inspectGoPackage(String filename, byte[] bytes) {
        Matcher matcher = GO_ARCHIVE.matcher(filename);
        if (!matcher.matches()) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "Go 包文件名须为 devmind-agent-runner-go-<version>-<os>-<arch>.zip|.tar.gz");
        }
        GoPackageSpec spec = new GoPackageSpec(matcher.group(1), matcher.group(2), matcher.group(3));
        boolean windows = "windows".equals(spec.os());
        if (windows != ".zip".equals(matcher.group(4))) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "Windows Go 包必须为 .zip，Linux/macOS 必须为 .tar.gz");
        }
        int binaries = windows ? inspectZip(bytes, spec.binaryName()) : inspectTarGz(bytes, spec.binaryName());
        if (binaries != 1) {
            throw new DevMindException(ErrorCode.BAD_REQUEST,
                    "Go 包必须且只能包含一个根目录可执行文件 " + spec.binaryName());
        }
        return spec;
    }

    private static int inspectZip(byte[] bytes, String binaryName) {
        int binaries = 0;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                validateArchivePath(entry.getName());
                if (binaryName.equals(entry.getName())) {
                    if (entry.isDirectory() || zip.read() < 0) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 可执行文件为空");
                    }
                    binaries++;
                }
            }
            return binaries;
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不是合法的 Go zip 发布包: " + e.getMessage());
        }
    }

    /** 只读 tar 头并跳过数据，不解压上传内容；拒绝链接和异常条目。 */
    private static int inspectTarGz(byte[] bytes, String binaryName) {
        int binaries = 0;
        try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(bytes))) {
            byte[] header = new byte[512];
            while (true) {
                int read = input.readNBytes(header, 0, header.length);
                if (read == 0) {
                    break;
                }
                if (read != header.length) {
                    throw new EOFException("truncated tar header");
                }
                if (allZero(header)) {
                    break;
                }
                String name = tarString(header, 0, 100);
                String prefix = tarString(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
                validateArchivePath(name);
                long size = tarOctal(header, 124, 12);
                int type = header[156] & 0xff;
                if (type != 0 && type != '0' && type != '5') {
                    throw new DevMindException(ErrorCode.BAD_REQUEST, "Go tar 包不允许链接或特殊文件: " + name);
                }
                if (binaryName.equals(name)) {
                    if (type == '5' || size == 0) {
                        throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 可执行文件为空");
                    }
                    binaries++;
                }
                skipExactly(input, size);
                skipExactly(input, (512 - size % 512) % 512);
            }
            return binaries;
        } catch (IOException e) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "不是合法的 Go tar.gz 发布包: " + e.getMessage());
        }
    }

    private static void validateArchivePath(String name) {
        if (name == null || name.isBlank() || name.startsWith("/") || name.contains("\\") || name.contains(":")) {
            throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 包包含非法路径: " + name);
        }
        for (String segment : name.split("/")) {
            if ("..".equals(segment)) {
                throw new DevMindException(ErrorCode.BAD_REQUEST, "Go 包包含路径穿越: " + name);
            }
        }
    }

    private static boolean allZero(byte[] bytes) {
        for (byte value : bytes) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }

    private static String tarString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) {
            end++;
        }
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).strip();
    }

    private static long tarOctal(byte[] header, int offset, int length) throws IOException {
        String value = tarString(header, offset, length);
        if (value.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(value, 8);
        } catch (NumberFormatException e) {
            throw new IOException("invalid tar size");
        }
    }

    private static void skipExactly(InputStream input, long count) throws IOException {
        long remaining = count;
        while (remaining > 0) {
            long skipped = input.skip(remaining);
            if (skipped == 0) {
                if (input.read() < 0) {
                    throw new EOFException("truncated tar entry");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
