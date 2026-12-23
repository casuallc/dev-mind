package com.devmind.backup.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * CAP-125：PG 客户端工具与传输命令的 ProcessBuilder 封装（零新增 Java 依赖）。
 *
 * <p>安全红线：数据库密码只经子进程环境变量 {@code PGPASSWORD} 传入，禁上命令行
 * （命令行会进 ps/日志）。stderr 只保留尾巴（默认 2KB）进 errorMessage，防长输出撑库。</p>
 *
 * <p>方法均为可覆写设计：单测以子类注入假实现驱动状态机分支（不起真实进程）。</p>
 */
@Component
public class PgDumpRunner {

    private static final Logger log = LoggerFactory.getLogger(PgDumpRunner.class);

    /** stderr 尾巴截取上限（进 backup_record.error_message） */
    static final int STDERR_TAIL_LIMIT = 2048;

    /** 外部命令执行结果。 */
    public record ExecResult(int exitCode, String stderrTail, boolean timedOut) {
        public boolean ok() {
            return exitCode == 0 && !timedOut;
        }

        /** 失败原因一行话（进 errorMessage）。 */
        public String failureReason() {
            if (timedOut) {
                return "命令执行超时";
            }
            String tail = stderrTail == null || stderrTail.isBlank() ? "" : ": " + stderrTail;
            return "退出码 " + exitCode + tail;
        }
    }

    /** 数据库连接信息（从 spring.datasource.* 解析，密码不落地不回显）。 */
    public record PgDatasource(String host, int port, String database, String username, String password) {

        /**
         * 解析 jdbc:postgresql://host[:port]/db[?params]；非 PG URL 返回 null（能力置不可用）。
         */
        public static PgDatasource parse(String url, String username, String password) {
            if (url == null || !url.startsWith("jdbc:postgresql://")) {
                return null;
            }
            String rest = url.substring("jdbc:postgresql://".length());
            int q = rest.indexOf('?');
            if (q >= 0) {
                rest = rest.substring(0, q);
            }
            int slash = rest.indexOf('/');
            if (slash < 0 || slash == rest.length() - 1) {
                return null; // 缺库名
            }
            String hostPort = rest.substring(0, slash);
            String db = rest.substring(slash + 1);
            String host = hostPort;
            int port = 5432;
            int colon = hostPort.lastIndexOf(':');
            if (colon > 0) {
                host = hostPort.substring(0, colon);
                try {
                    port = Integer.parseInt(hostPort.substring(colon + 1));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            if (host.isBlank() || db.isBlank()) {
                return null;
            }
            return new PgDatasource(host, port, db, username, password);
        }
    }

    /**
     * pg_dump 逻辑备份（自定义格式 -Fc，支持 pg_restore --list 校验与选择性恢复）。
     */
    public ExecResult pgDump(String pgDumpPath, PgDatasource ds, Path output, Duration timeout) {
        List<String> cmd = List.of(
                resolve(pgDumpPath, "pg_dump"),
                "-Fc",
                "-h", ds.host(),
                "-p", String.valueOf(ds.port()),
                "-U", ds.username(),
                "-d", ds.database(),
                "-f", output.toAbsolutePath().toString());
        return run(cmd, Map.of("PGPASSWORD", ds.password() == null ? "" : ds.password()), timeout);
    }

    /** 可读性校验：pg_restore --list 能列出目录即产物可读。 */
    public ExecResult pgRestoreList(String pgDumpPath, Path file, Duration timeout) {
        List<String> cmd = List.of(resolve(pgDumpPath, "pg_restore"), "--list",
                file.toAbsolutePath().toString());
        return run(cmd, Map.of(), timeout);
    }

    /** 深校验用：建临时库。 */
    public ExecResult createDatabase(String pgDumpPath, PgDatasource ds, String dbName, Duration timeout) {
        List<String> cmd = List.of(resolve(pgDumpPath, "createdb"),
                "-h", ds.host(), "-p", String.valueOf(ds.port()), "-U", ds.username(), dbName);
        return run(cmd, Map.of("PGPASSWORD", ds.password() == null ? "" : ds.password()), timeout);
    }

    /** 深校验用：把 dump 灌入临时库。 */
    public ExecResult restoreInto(String pgDumpPath, PgDatasource ds, String dbName, Path file, Duration timeout) {
        List<String> cmd = List.of(resolve(pgDumpPath, "pg_restore"),
                "-h", ds.host(), "-p", String.valueOf(ds.port()), "-U", ds.username(),
                "-d", dbName, file.toAbsolutePath().toString());
        return run(cmd, Map.of("PGPASSWORD", ds.password() == null ? "" : ds.password()), timeout);
    }

    /** 深校验用：删临时库（失败只记日志，不影响主流程判定）。 */
    public ExecResult dropDatabase(String pgDumpPath, PgDatasource ds, String dbName, Duration timeout) {
        List<String> cmd = List.of(resolve(pgDumpPath, "dropdb"),
                "-h", ds.host(), "-p", String.valueOf(ds.port()), "-U", ds.username(),
                "--if-exists", dbName);
        return run(cmd, Map.of("PGPASSWORD", ds.password() == null ? "" : ds.password()), timeout);
    }

    /** 传输/清理类命令（cp/scp/ssh 等，无数据库凭据）。 */
    public ExecResult runPlain(List<String> command, Duration timeout) {
        return run(command, Map.of(), timeout);
    }

    /** 需要读 stdout 的命令结果（ssh sha256sum / 远端列目录等）。 */
    public record CapturedResult(int exitCode, String stdout, String stderrTail, boolean timedOut) {
        public boolean ok() {
            return exitCode == 0 && !timedOut;
        }

        public String failureReason() {
            if (timedOut) {
                return "命令执行超时";
            }
            String tail = stderrTail == null || stderrTail.isBlank() ? "" : ": " + stderrTail;
            return "退出码 " + exitCode + tail;
        }
    }

    /** 同 {@link #run} 但带回 stdout（供对端 sha256sum / ls 读取）。 */
    public CapturedResult runCapture(List<String> command, Duration timeout) {
        RawResult raw = exec(command, Map.of(), timeout);
        return new CapturedResult(raw.exitCode(), raw.stdout(), raw.stderrTail(), raw.timedOut());
    }

    /**
     * 解析工具可执行文件：pgDumpPath 为空 → 裸命令名走 PATH；指向目录 → 目录下同名工具
     * （Windows 补 .exe）；指向 pg_dump 二进制本体 → 同目录推导目标工具。
     */
    static String resolve(String pgDumpPath, String tool) {
        if (pgDumpPath == null || pgDumpPath.isBlank()) {
            return tool;
        }
        Path p = Path.of(pgDumpPath.trim());
        if (Files.isDirectory(p)) {
            return p.resolve(isWindows() ? tool + ".exe" : tool).toString();
        }
        String fileName = p.getFileName() == null ? "" : p.getFileName().toString();
        if (fileName.startsWith("pg_dump")) {
            String sibling = isWindows() ? tool + ".exe" : tool;
            return p.resolveSibling(sibling).toString();
        }
        // 配置了别的名字的二进制：pg_dump 原样用，其余工具回退 PATH
        return "pg_dump".equals(tool) ? p.toString() : tool;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** 通用执行：等超时、收 stderr 尾巴。 */
    public ExecResult run(List<String> command, Map<String, String> extraEnv, Duration timeout) {
        RawResult raw = exec(command, extraEnv, timeout);
        return new ExecResult(raw.exitCode(), raw.stderrTail(), raw.timedOut());
    }

    private record RawResult(int exitCode, String stdout, String stderrTail, boolean timedOut) {
    }

    private RawResult exec(List<String> command, Map<String, String> extraEnv, Duration timeout) {
        Process process;
        try {
            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);
            pb.environment().putAll(extraEnv);
            process = pb.start();
        } catch (IOException e) {
            return new RawResult(-1, "", tail("启动命令失败: " + e.getMessage()), false);
        }
        // stdout 可能不需要（pg_dump 产物走 -f 文件），但要把流读空防子进程阻塞
        ByteCollector stdout = new ByteCollector(process.getInputStream());
        ByteCollector stderr = new ByteCollector(process.getErrorStream());
        stdout.start();
        stderr.start();
        try {
            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new RawResult(-1, "", tail(stderr.text()), true);
            }
            stdout.join(2000);
            stderr.join(2000);
            return new RawResult(process.exitValue(), stdout.text(), tail(stderr.text()), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return new RawResult(-1, "", "命令执行被中断", false);
        }
    }

    static String tail(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        return t.length() <= STDERR_TAIL_LIMIT ? t : t.substring(t.length() - STDERR_TAIL_LIMIT);
    }

    /** 后台读流线程：防子进程输出撑满管道缓冲区导致死锁。 */
    private static final class ByteCollector extends Thread {
        private final InputStream in;
        private volatile String text = "";

        ByteCollector(InputStream in) {
            this.in = in;
            setDaemon(true);
        }

        @Override
        public void run() {
            try {
                byte[] buf = in.readAllBytes();
                text = new String(buf, StandardCharsets.UTF_8);
            } catch (IOException e) {
                log.debug("读取子进程输出流异常: {}", e.getMessage());
            }
        }

        String text() {
            return text;
        }
    }
}
