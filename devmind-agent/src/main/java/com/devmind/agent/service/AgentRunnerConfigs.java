package com.devmind.agent.service;

import com.devmind.agent.dto.RunnerConfigFieldView;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CAP-126 Go runner runner.json 完整建议稿与全字段说明（服务端单一来源）。
 * 字段集合以 devmind-agent-runner-go/cmd/devmind-agent-runner-go/config.go 的 settings 为准
 * （27 项，顺序与结构体一致）；Go 新增配置字段时必须同步本类字段说明与测试。
 *
 * <p>只生成建议文本，不读取/不回写节点实际文件，不包含 token 值。</p>
 */
public final class AgentRunnerConfigs {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** 内置只读终端档（与 Go terminal.readCommands 一致，显式写入避免空数组=全禁用的歧义）。 */
    private static final List<String> READ_COMMANDS = List.of(
            "ls", "dir", "pwd", "cat", "type", "head", "tail", "find", "grep", "echo",
            "wc", "du", "df", "tree", "which", "where", "git", "true", "false");

    /** 内置绑定工作区写档（与 Go terminal.writeCommands 一致）。 */
    private static final List<String> WRITE_COMMANDS = concat(READ_COMMANDS, List.of(
            "git:*", "cp", "mv", "mkdir", "touch", "tee", "sed", "ln", "chmod",
            "mvn", "./mvnw", "mvnw.cmd", "npm", "npx", "node", "yarn", "pnpm",
            "gradle", "./gradlew", "gradlew.bat", "javac", "java", "tar", "zip", "unzip"));

    private static final List<String> EXEC_ALLOWLIST_LINUX = List.of(
            "git", "mvn", "./mvnw", "npm", "npx", "node", "yarn", "pnpm",
            "java", "javac", "./gradlew", "gradle", "python3", "python", "docker", "bash", "sh");

    private static final List<String> EXEC_ALLOWLIST_WINDOWS = List.of(
            "git", "mvn", "npm", "npx", "node", "java", "./gradlew", "gradlew.bat", "python", "py");

    private AgentRunnerConfigs() {
    }

    /** 生成结果：建议稿 JSON、字段说明表（generatedValue 与 config 文本一致）与注意事项。 */
    public record Generated(String config, List<RunnerConfigFieldView> fields, List<String> notes) {
    }

    /**
     * @param os        目标系统 windows / linux（小写）
     * @param serverUrl 已推导好的 ws/wss 入口（含 /ws/agent）
     */
    public static Generated generate(String os, String serverUrl) {
        boolean windows = "windows".equalsIgnoreCase(os);
        boolean wss = serverUrl != null && serverUrl.startsWith("wss://");
        String execShell = windows ? "C:\\Program Files\\Git\\bin\\bash.exe" : "/bin/bash";
        String caFile = wss ? "ca.pem" : "";

        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("serviceName", "devmind-agent");
        cfg.put("serverUrl", serverUrl);
        cfg.put("workspaceRoot", "workspaces");
        cfg.put("worklogRoot", "worklog");
        cfg.put("projectPaths", new LinkedHashMap<String, String>());
        cfg.put("execAllowlist", windows ? EXEC_ALLOWLIST_WINDOWS : EXEC_ALLOWLIST_LINUX);
        cfg.put("execShell", execShell);
        cfg.put("terminalAllowlist", READ_COMMANDS);
        cfg.put("terminalWriteAllowlist", WRITE_COMMANDS);
        cfg.put("terminalAllowRedirect", false);
        cfg.put("terminalTimeoutSec", 60);
        cfg.put("scanToolPaths", new LinkedHashMap<String, String>());
        cfg.put("workDir", "");
        cfg.put("labels", new ArrayList<String>());
        cfg.put("toolchainPaths", new LinkedHashMap<String, String>());
        cfg.put("toolchainRefreshMinutes", 10);
        cfg.put("buildGcHours", 24);
        cfg.put("gcDays", 14);
        cfg.put("worktreeGcDays", 7);
        cfg.put("gcInitialDelayMinutes", 10);
        cfg.put("gcIntervalMinutes", 360);
        cfg.put("claudePath", "claude");
        cfg.put("claudeConfigDir", "claude-config");
        cfg.put("tokenFile", "runner.token");
        cfg.put("caFile", caFile);
        cfg.put("logFile", "logs/runner.log");
        cfg.put("maxConcurrent", 4);

        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(cfg);
        List<RunnerConfigFieldView> fields = fields(cfg, windows);
        List<String> notes = List.of(
                "这是按当前平台入口与目标系统生成的完整建议稿，不是节点上正在运行的 runner.json；替换前请先备份节点原文件。",
                "execShell 非空时协议版本上报 v27（含终端/终端工作区/出口隧道等完整能力）；留空只会以协议 v2 连接，终端不可用。",
                "execShell 是管理员显式授权的整段脚本兼容模式：启用后请按目标机实际构建链最小化 execAllowlist，不要无脑放行 bash/sh。",
                "配置中所有相对路径都相对 runner.json 所在目录解析；文件写好后先用 -config runner.json -check-config 预检，再重启 runner/服务。",
                "token 不写入 runner.json：把节点 token（创建节点时仅显示一次）单行写入 tokenFile 并收敛文件权限；也可用环境变量 DEVMIND_RUNNER_TOKEN。",
                wss
                        ? "当前为 wss 入口：自签/私有 CA 需把平台 CA PEM 写到 runner.json 同目录的 ca.pem（一键安装脚本会自动写入）。"
                        : "当前为 ws 入口（无 TLS）：caFile 保持空串；跨机部署建议改为 wss。");
        return new Generated(json, fields, notes);
    }

    private static List<RunnerConfigFieldView> fields(Map<String, Object> cfg, boolean windows) {
        boolean wss = String.valueOf(cfg.get("serverUrl")).startsWith("wss://");
        List<RunnerConfigFieldView> out = new ArrayList<>();
        out.add(field(cfg, "serviceName", "string", false,
                "使用一键安装脚本时由服务名/unit 名或 DEVMIND_RUNNER_SERVICE_NAME 上报，填 devmind-agent 保持一致",
                "hello 上报的服务/unit 名称，用于运行身份展示与「修改执行用户」引导。",
                "Windows 填 SCM 服务名、Linux 填 systemd unit 名；使用一键安装脚本时填 devmind-agent；裸进程可留空或删去。",
                "devmind-agent"));
        out.add(field(cfg, "serverUrl", "string", true,
                "平台地址（浏览器/反代入口）把 http(s) 换成 ws(s)，追加 /ws/agent",
                "平台 Agent WebSocket 入口地址；跨机必须使用 wss，只允许 ws/wss，不能携带 token、用户信息或 fragment。",
                "填 wss://<平台访问域名>:<端口>/ws/agent（本建议稿已按当前请求入口自动推导；有反向代理时以对外域名为准）。",
                "wss://devmind.example.com/ws/agent"));
        out.add(field(cfg, "workspaceRoot", "string", true,
                "必填路径，如 workspaces 或 D:\\devmind\\workspaces",
                "runner 工作区根目录：仓库缓存、worktree、会话/问答沙箱都在其下，磁盘占用统计也只统计此目录。",
                "绝对路径，或相对 runner.json 所在目录的路径（如 workspaces）；目录须存在或可创建，且运行账号可读写。",
                "workspaces"));
        out.add(field(cfg, "worklogRoot", "string", false,
                "留空 = 运行账号的 ~/worklog；建议单独数据盘路径",
                "工作日志草稿根目录；每个用户在下面拥有独立持久目录，已有草稿与 Git 元数据保留。",
                "绝对路径或相对 runner.json 目录的路径；不使用工作日志会话时可留空或删去该项。",
                "worklog"));
        out.add(field(cfg, "projectPaths", "object", false,
                "{\"<平台项目ID>\": \"<节点本地目录>\"}",
                "无远程仓库项目的本地目录映射（项目 ID → 节点已有目录）；会话关闭后保留映射目录。",
                "key 填平台项目 ID（如 lj606ymb），value 填节点上的绝对路径或相对 runner.json 的路径；无映射且无仓库的会话走 <workspaceRoot>/_session/<sessionId> 沙箱。",
                "{\"lj606ymb\":\"/data/repos/app\"}"));
        out.add(field(cfg, "execAllowlist", "string[]", true,
                windows
                        ? "建议起点：git/mvn/npm/npx/node/java/./gradlew/gradlew.bat/python/py 等原生程序"
                        : "建议起点：git/mvn/./mvnw/npm/npx/node/yarn/pnpm/java/javac/./gradlew/gradle/python3/python/docker/bash/sh",
                "exec 帧脚本白名单。execShell 为空时按「程序名或绝对路径」精确匹配每行首 token；execShell 非空时按每行首 token 的前缀匹配（内置 shell 关键字自动豁免）；空数组拒绝所有 exec。",
                "逐项填允许的程序名或前缀（如 mvn、npm、./gradlew），按该节点实际构建/部署/测试命令最小化；Windows 不能直接执行 .cmd/.bat，请用原生命令名或交给 Git Bash。不要无脑放行 bash/sh 之外的任意解释器。",
                windows ? "[\"git\",\"mvn\",\"npm\",\"node\"]" : "[\"git\",\"mvn\",\"./mvnw\",\"npm\",\"node\"]"));
        out.add(field(cfg, "execShell", "string", false,
                "留空 = 协议 v2、字面参数 exec、无终端；填原生 shell 可执行文件 = 协议 v27",
                "整段脚本兼容执行所用 shell。非空时 hello 上报完整协议 v27，能力覆盖整段脚本 exec、持久终端、终端工作区、实时视图、出口隧道等；为空只上报 v2。",
                windows
                        ? "填 Git Bash 的原生 bash.exe 绝对路径（如 C:\\Program Files\\Git\\bin\\bash.exe；未装 Git for Windows 需先安装）；不能填 .cmd/.bat，Windows 系统自带 cmd 不支持。"
                        : "填 bash 的原生可执行文件，如 /bin/bash（或 bash 按 PATH 解析）；不能是 .cmd/.bat；注意需要该账号可执行。",
                windows ? "C:\\Program Files\\Git\\bin\\bash.exe" : "/bin/bash"));
        out.add(field(cfg, "terminalAllowlist", "string[]", false,
                "省略该字段 = 内置只读档；显式 [] = 禁止全部终端命令；建议稿显式写出内置只读命令",
                "会话终端（非绑定工作区）命令白名单；未配置（字段缺席/null）使用内置只读档（ls/cat/git 等），显式空数组拒绝一切终端命令。",
                "保留建议稿列表即只读终端；要更严格可删项；支持 git:* 这类前缀项；除非要关闭终端，切勿填 []。",
                "[\"ls\",\"cat\",\"git\",\"grep\"]"));
        out.add(field(cfg, "terminalWriteAllowlist", "string[]", false,
                "省略该字段 = 绑定工作区用内置写档；显式 [] = 全拒绝；建议稿显式写出内置写档",
                "绑定终端工作区（term-/req-/sid- 键）的写档白名单；省略时使用内置写档（git:*、cp/mv/mkdir/sed、构建工具、单目标重定向）；显式空数组拒绝全部协议内命令；非空列表完全覆盖内置写档。",
                "默认保留建议稿的内置写档即可，无需额外填写；要收紧可删项（如去掉 tar/zip）；填 [] 会禁用绑定工作区终端。",
                "[\"ls\",\"git:*\",\"cp\",\"mv\",\"mvn\"]"));
        out.add(field(cfg, "terminalAllowRedirect", "boolean", false,
                "false（绑定工作区重定向恒开且受根目录约束）",
                "未绑定会话的终端是否允许单个目标 > / >> 重定向；绑定工作区始终允许且受工作区根目录约束。",
                "只读终端保持 false；确实需要终端写文件时再设 true，同时确认 terminalAllowlist 已放开对应写命令。",
                "false"));
        out.add(field(cfg, "terminalTimeoutSec", "integer", false,
                "0 = 使用默认 60 秒；合法范围 0..60",
                "单条终端命令的超时秒数；0 不是无超时，而是回落 60 秒；大于 60 或小于 0 配置校验失败。",
                "填 1..60 的整数，默认 60 即可。",
                "60"));
        out.add(field(cfg, "scanToolPaths", "object", false,
                "键仅支持 sca / sast / secrets；未配置走 PATH",
                "CAP-66 安全扫描三引擎的工具路径：sca=dependency-check、sast=semgrep、secrets=gitleaks。",
                "value 填可执行文件或所在 bin 目录（绝对路径或相对 runner.json 目录）；不扫描可留 {}；节点缺工具时对应扫描会报 scan tool unavailable。",
                "{\"sca\":\"/opt/dependency-check/bin\",\"sast\":\"/usr/local/bin/semgrep\"}"));
        out.add(field(cfg, "workDir", "string", false,
                "留空 = <workspaceRoot>/work",
                "无仓库且无项目映射时 exec 帧的执行工作目录。",
                "填绝对路径或相对 runner.json 的路径，须存在且运行账号可写；一般留空即可。",
                "work"));
        out.add(field(cfg, "labels", "string[]", false,
                "[]（为空时沿用平台页面配置的节点标签）",
                "节点标签数组；非空时随 hello 上报并覆盖平台「Agent 节点」页面编辑的标签，用于会话标签调度匹配。",
                "每个标签一个数组元素，不能含逗号/换行；留 [] 则使用平台上配置的标签。",
                "[\"linux\",\"build\"]"));
        out.add(field(cfg, "toolchainPaths", "object", false,
                "键仅支持 java/mvn/node/npm/docker/git/python",
                "工具链探测显式路径：启动探测优先使用，探测失败回退节点 PATH；结果随 hello 与心跳上报，供执行预检与程序型用例选择运行时。",
                "value 填可执行文件或 bin 目录（绝对路径或相对 runner.json 目录）；如 java 填 /opt/jdk-21/bin 或 /opt/jdk-21/bin/java；没有特殊路径可留 {}。",
                "{\"java\":\"/opt/jdk-21/bin\",\"mvn\":\"/opt/maven/bin\"}"));
        out.add(field(cfg, "toolchainRefreshMinutes", "integer", false,
                "10；0 = 仅启动时探测一次",
                "工具链周期重探测间隔（分钟）；探测结果变化随下一次心跳上报。",
                "填非负整数；在节点上新装运行时后，等待一个周期或重启 runner 即刷新。",
                "10"));
        out.add(field(cfg, "buildGcHours", "integer", false,
                "24；0 = 关闭构建目录回收",
                "构建工作区保留小时数（按最近一次构建使用时间）；回收范围仅限独占 workspaceRoot 下已登记 Git 缓存的 detached 构建工作树，使用中/人工锁定/归属未确认的目录保留。",
                "填非负整数；磁盘紧张可调小，需要长期保留构建现场可调大或设 0。",
                "24"));
        out.add(field(cfg, "gcDays", "integer", false,
                "14；0 = 关闭",
                "问答沙箱与旧布局会话目录保留天数；有用户改动、未登记或远端未包含本地提交的目录不回收。",
                "填非负整数。",
                "14"));
        out.add(field(cfg, "worktreeGcDays", "integer", false,
                "7；0 = 关闭",
                "需求工作树保留天数；仅回收已登记、无改动且远端已包含本地提交的工作树。",
                "填非负整数。",
                "7"));
        out.add(field(cfg, "gcInitialDelayMinutes", "integer", false,
                "10",
                "runner 启动后首次垃圾回收巡检的延迟分钟数。",
                "填非负整数。",
                "10"));
        out.add(field(cfg, "gcIntervalMinutes", "integer", false,
                "360；必须 > 0",
                "垃圾回收巡检周期（分钟）；0 或负数配置校验失败。",
                "填正整数，默认 360（6 小时）。",
                "360"));
        out.add(field(cfg, "claudePath", "string", false,
                "默认 \"claude\"（按平台 PATH 探测）",
                "Claude CLI 可执行文件；支持程序名或绝对路径，必须是原生可执行文件（Windows 拒绝 .cmd/.bat，请用原生 claude.exe）。",
                "服务模式建议填绝对路径；Linux 如 /usr/local/bin/claude，Windows 如 C:\\Users\\<账户>\\.local\\bin\\claude.exe；可用 -check-config 验证路径可用。",
                windows ? "C:\\Users\\runner\\.local\\bin\\claude.exe" : "/usr/local/bin/claude"));
        out.add(field(cfg, "claudeConfigDir", "string", false,
                "留空时默认 <workspaceRoot>/claude-config",
                "Claude CLI 的配置/凭据目录（登录态与 settings）；运行账号必须可读写，服务账号需能访问已登录的 Claude 凭据。",
                "填绝对路径或相对 runner.json 的路径；服务账号与手工登录账号不同时，指向该账号可用的 Claude 配置目录或独立预置目录。",
                "claude-config"));
        out.add(field(cfg, "tokenFile", "string", false,
                "留空时须由环境变量 DEVMIND_RUNNER_TOKEN 提供 token",
                "单行节点 token（dmag_...）所在文件；相对路径按 runner.json 目录解析；启动时读入后从子进程环境移除。",
                "填相对文件名 runner.token；token 只在创建节点时显示一次，不要写进 runner.json；Linux 用 chmod 600，Windows 用 icacls 只授权运行账号/管理员。",
                "runner.token"));
        out.add(field(cfg, "caFile", "string", false,
                wss ? "wss + 自签/私有 CA 时必填；公开 CA 留空" : "ws 入口保持空串；仅 wss 可用",
                "私有 CA/自签证书 PEM 文件，仅用于本 runner 连接平台，仍校验主机名与证书有效期；serverUrl 不是 wss 时配置该项会校验失败。",
                wss
                        ? "一键安装脚本在 wss 下会自动写出 ca.pem；手工部署请把平台 CA 的 PEM 放到 runner.json 同目录并填 ca.pem；平台用公开 CA 签发时留空串。"
                        : "当前 serverUrl 为 ws（无 TLS），保持空串；改为 wss 后再配 ca.pem。",
                "ca.pem"));
        out.add(field(cfg, "logFile", "string", false,
                "留空输出到标准输出（服务模式由服务日志收集）",
                "runner 日志文件路径；一键安装脚本以 -log-file 覆盖为 <安装目录>/logs/runner.log。",
                "填相对 runner.json 的 logs/runner.log 或绝对路径，确保运行账号可写。",
                "logs/runner.log"));
        out.add(field(cfg, "maxConcurrent", "integer", false,
                "2（默认值）；合法范围 1..16",
                "同时执行的任务上限（会话/问答/构建/exec 等），超出排队；低于 1 或高于 16 配置校验失败。",
                "按节点 CPU/内存与 Claude 并发承受能力填 1..16 的整数；安装脚本默认写 4。",
                "4"));
        return out;
    }

    private static RunnerConfigFieldView field(Map<String, Object> cfg, String name, String type,
                                               boolean required, String defaultValue, String description,
                                               String howToFill, String example) {
        Object value = cfg.get(name);
        String generated = value == null ? "（未写入）" : MAPPER.writeValueAsString(value);
        return new RunnerConfigFieldView(name, type, required, defaultValue, generated,
                description, howToFill, example);
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return List.copyOf(out);
    }
}
