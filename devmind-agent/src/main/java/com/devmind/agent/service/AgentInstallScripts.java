package com.devmind.agent.service;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * CAP-21 一键安装脚本模板（服务端单一来源；前端下载/一条命令均走
 * {@code GET /api/agent-nodes/{id}/install-script}，不再浏览器端拼装）。
 *
 * <p>CAP-121 起仅安装 Go runner：按目标机 OS/架构下载对应发布包，生成 runner.json
 * 和独立 token 文件。默认注册原生 Windows 服务或 Linux systemd；无管理员/root 权限时
 * 降级后台启动，{@code --no-service} / {@code -NoService} 强制后台。</p>
 *
 * <p>自签或私有 CA 的 HTTPS/WSS 端点由 FR-11 自动内置 CA（caPem 非空时 base64 注入脚本，
 * 安装下载与 runner 运行期校验共用写出的 ca.pem）；显式 -CAFile/--ca-file 参数仍可覆盖内置值。
 * 不生成 trust-all 配置。token 为 null 时生成参数化版。</p>
 */
public final class AgentInstallScripts {

    private AgentInstallScripts() {
    }

    /** Windows PowerShell 版。含中文，下发/落地必须带 UTF-8 BOM（PS 5.1 无 BOM 按 GBK 解析）。 */
    public static String windows(String serverUrl, String downloadUrl, String token, String caPem) {
        boolean embedded = token != null;
        String usage = embedded
                ? "powershell -ExecutionPolicy Bypass -File install-runner.ps1 [-NoService] [-CAFile <ca.pem>]"
                : "powershell -ExecutionPolicy Bypass -File install-runner.ps1 -Token dmag_xxx [-NoService] [-CAFile <ca.pem>]";
        return Template.WINDOWS
                .replace("%TOKEN%", embedded ? token : "")
                .replace("%USAGE%", usage)
                .replace("%EMBEDDED_NOTE%", embedded ? ",已内嵌节点 token" : ",token 需运行时传入")
                .replace("%SERVER_URL%", serverUrl)
                .replace("%DOWNLOAD_URL%", downloadUrl)
                .replace("%CA_B64%", caPem == null ? "" : base64(caPem));
    }

    /** Linux/bash 版（LF 行尾，无 BOM）。 */
    public static String linux(String serverUrl, String downloadUrl, String token, String caPem) {
        boolean embedded = token != null;
        String usage = embedded
                ? "sudo bash install-runner.sh [--no-service] [--ca-file <ca.pem>]"
                : "sudo bash install-runner.sh dmag_xxx [--no-service] [--ca-file <ca.pem>]";
        return Template.LINUX
                .replace("%TOKEN%", embedded ? token : "")
                .replace("%USAGE%", usage)
                .replace("%EMBEDDED_NOTE%", embedded ? ",已内嵌节点 token" : "")
                .replace("%SERVER_URL%", serverUrl)
                .replace("%DOWNLOAD_URL%", downloadUrl)
                .replace("%CA_B64%", caPem == null ? "" : base64(caPem));
    }

    /** PEM 转单行 base64 注入模板：base64 字符集对 PS 单引号/bash 双引号均安全，规避多行 here-string 坑。 */
    private static String base64(String pem) {
        return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII));
    }

    /** 模板。占位符 %SERVER_URL%/%DOWNLOAD_URL%/%TOKEN%/%USAGE%/%EMBEDDED_NOTE%/%CA_B64%。 */
    private static final class Template {

        static final String WINDOWS = """
# devmind Go agent-runner 一键安装(由平台生成%EMBEDDED_NOTE%)
# 用法(建议管理员 PowerShell,注册系统服务): %USAGE%
param(
  [string]$Token = '%TOKEN%',
  [string]$InstallDir = "$env:USERPROFILE\\devmind-runner",
  [string]$CAFile,
  [string]$ClaudePath = 'claude',
  [switch]$NoService
)
$ErrorActionPreference = 'Stop'
if (-not $Token) { throw '缺少节点 token,请传入 -Token <dmag_xxx>' }

$arch = if ($env:PROCESSOR_ARCHITEW6432) { $env:PROCESSOR_ARCHITEW6432 } else { $env:PROCESSOR_ARCHITECTURE }
switch ($arch.ToUpperInvariant()) {
  'AMD64' { $arch = 'amd64' }
  'ARM64' { $arch = 'arm64' }
  default { throw "不支持的 Windows 架构 $arch;请上传对应 amd64/arm64 Go 包或手工部署" }
}

New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
$InstallDir = (Resolve-Path $InstallDir).Path
$runner = Join-Path $InstallDir 'devmind-agent-runner-go.exe'
$archive = Join-Path $InstallDir 'runner-package.zip'
$stage = Join-Path $InstallDir ('.install-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $stage | Out-Null

# 0. CA 就绪：显式 -CAFile 优先，其次平台内置 CA（自签/私有 CA 站点由服务端注入，免手工准备）。
$caPath = Join-Path $InstallDir 'ca.pem'
if ($CAFile) {
  Copy-Item -LiteralPath (Resolve-Path $CAFile).Path -Destination $caPath -Force
  Write-Host '[install] 使用显式 CA(-CAFile)'
} elseif ('%CA_B64%') {
  [IO.File]::WriteAllText($caPath, [Text.Encoding]::ASCII.GetString([Convert]::FromBase64String('%CA_B64%')), (New-Object Text.UTF8Encoding($false)))
  Write-Host '[install] 已写入平台内置 CA(ca.pem)'
}
$hasCa = Test-Path -LiteralPath $caPath -PathType Leaf

try {
  # 1. 下载并解出固定文件名。CA 同时用于安装下载和 runner 的 WSS 校验。
  $download = "%DOWNLOAD_URL%?type=GO&os=windows&arch=$arch&token=$([Uri]::EscapeDataString($Token))"
  Write-Host "[install] 下载 Go runner ($arch)..."
  if ($hasCa) {
    & curl.exe --fail --silent --show-error --location --cacert $caPath --output $archive $download
    if ($LASTEXITCODE -ne 0) { throw "下载失败(curl exit $LASTEXITCODE);请确认 CA 和对应平台 Go 包" }
  } else {
    try {
      Invoke-WebRequest -Uri $download -OutFile $archive -UseBasicParsing
    } catch {
      throw "下载失败:$($_.Exception.Message)。请确认对应平台 Go 包已上传;自签/私有 CA 站点请用 -CAFile <ca.pem>"
    }
  }
  Expand-Archive -LiteralPath $archive -DestinationPath $stage -Force
  $staged = Join-Path $stage 'devmind-agent-runner-go.exe'
  if (-not (Test-Path -LiteralPath $staged -PathType Leaf)) { throw '发布包缺少 devmind-agent-runner-go.exe' }

  # 2. 写 JSON 配置和独立 token 文件。相对路径均以 runner.json 所在目录解析。
  $config = [ordered]@{
    serverUrl = '%SERVER_URL%'
    workspaceRoot = 'workspaces'
    worklogRoot = 'worklog'
    claudePath = $ClaudePath
    claudeConfigDir = 'claude-config'
    tokenFile = 'runner.token'
    logFile = 'logs/runner.log'
    maxConcurrent = 4
  }
  if ($hasCa) { $config.caFile = 'ca.pem' }
  $conf = Join-Path $InstallDir 'runner.json'
  $utf8 = New-Object Text.UTF8Encoding($false)
  [IO.File]::WriteAllText($conf, ($config | ConvertTo-Json), $utf8)
  $tokenPath = Join-Path $InstallDir 'runner.token'
  [IO.File]::WriteAllText($tokenPath, $Token, $utf8)
  # 禁用继承，仅保留当前安装用户、LocalSystem 与 Administrators；裸进程/默认服务均可读取。
  $currentSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
  & icacls.exe $tokenPath /inheritance:r /grant:r ('*{0}:F' -f $currentSid) '*S-1-5-18:F' '*S-1-5-32-544:F' | Out-Null
  if ($LASTEXITCODE -ne 0) { throw "收敛 token 文件权限失败(exit $LASTEXITCODE)" }

  # 3. 隐藏窗口后台启动;PID 用于运维清理,运行日志见 logs/runner.log。
  function Start-Background {
    $process = Start-Process -FilePath $runner `
      -ArgumentList '-config', ('"' + $conf + '"') `
      -WorkingDirectory $InstallDir -WindowStyle Hidden -PassThru `
      -RedirectStandardOutput (Join-Path $InstallDir 'runner.console.log') `
      -RedirectStandardError (Join-Path $InstallDir 'runner.console.err.log')
    [IO.File]::WriteAllText((Join-Path $InstallDir 'runner.pid'), [string]$process.Id)
    Write-Host "[install] 完成(后台模式):pid=$($process.Id),目录 $InstallDir"
  }

  $ServiceName = if ($env:DEVMIND_SERVICE_NAME) { $env:DEVMIND_SERVICE_NAME } else { 'devmind-agent' }
  $isAdmin = (New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
  if ($NoService -or -not $isAdmin) {
    if (-not $NoService) { Write-Host '[install] 当前非管理员,无法注册 Windows 服务,降级为后台启动' }
    Move-Item -LiteralPath $staged -Destination $runner -Force
    Start-Background
  } else {
    # 4. 原生 SCM 服务;-service 让 runner 上报服务模式并驱动后续界面升级。
    $existing = Get-Service -Name $ServiceName -ErrorAction SilentlyContinue
    if ($existing -and $existing.Status -ne 'Stopped') {
      Stop-Service -Name $ServiceName -Force
    }
    Move-Item -LiteralPath $staged -Destination $runner -Force
    $logFile = Join-Path $InstallDir 'logs/runner.log'
    $binPath = '"{0}" -service "{1}" -config "{2}" -log-file "{3}"' -f $runner, $ServiceName, $conf, $logFile
    if ($existing) {
      Write-Host "[install] 服务 $ServiceName 已存在,更新为 Go runner"
      & sc.exe config $ServiceName binPath= $binPath start= auto | Out-Null
      if ($LASTEXITCODE -ne 0) { throw "更新服务失败(exit $LASTEXITCODE)" }
    } else {
      Write-Host "[install] 注册 Windows 服务 $ServiceName"
      New-Service -Name $ServiceName -DisplayName 'Dev-Mind Go Agent Runner' `
        -Description 'Dev-Mind agent runner (CAP-121 Go executor)' `
        -BinaryPathName $binPath -StartupType Automatic | Out-Null
    }
    & sc.exe failure $ServiceName reset= 86400 actions= restart/5000/restart/5000/restart/5000 | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "配置服务恢复策略失败(exit $LASTEXITCODE)" }
    Start-Service -Name $ServiceName
    Write-Host "[install] 完成(服务模式):服务 $ServiceName 已启动,目录 $InstallDir"
  }
} finally {
  Remove-Item -LiteralPath $stage -Recurse -Force -ErrorAction SilentlyContinue
  Remove-Item -LiteralPath $archive -Force -ErrorAction SilentlyContinue
}
Write-Host '[install] 到平台「Agent 节点」页确认节点已 ONLINE'
""";

        static final String LINUX = """
#!/usr/bin/env bash
# devmind Go agent-runner 一键安装(由平台生成%EMBEDDED_NOTE%)
# 用法(注册系统服务需 root,建议 sudo): %USAGE%
set -euo pipefail
umask 077

NO_SERVICE=0
TOKEN="%TOKEN%"
CA_FILE=""
CA_B64="%CA_B64%"
CLAUDE_PATH="claude"
while [ "$#" -gt 0 ]; do
  case "$1" in
    --no-service) NO_SERVICE=1 ;;
    --ca-file)
      shift
      [ "$#" -gt 0 ] || { echo '[install] --ca-file 缺少路径' >&2; exit 1; }
      CA_FILE="$1"
      ;;
    --ca-file=*) CA_FILE="${1#*=}" ;;
    --claude-path)
      shift
      [ "$#" -gt 0 ] || { echo '[install] --claude-path 缺少路径' >&2; exit 1; }
      CLAUDE_PATH="$1"
      ;;
    --claude-path=*) CLAUDE_PATH="${1#*=}" ;;
    *)
      if [ -z "$TOKEN" ]; then TOKEN="$1"; else echo "[install] 未知参数: $1" >&2; exit 1; fi
      ;;
  esac
  shift
done
if [ -z "$TOKEN" ]; then
  echo '[install] 缺少节点 token: bash install-runner.sh <dmag_xxx>' >&2
  exit 1
fi

case "$(uname -m)" in
  x86_64|amd64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) echo "[install] 不支持的 Linux 架构 $(uname -m);请上传对应 amd64/arm64 Go 包或手工部署" >&2; exit 1 ;;
esac

INSTALL_DIR="${DEVMIND_INSTALL_DIR:-$HOME/devmind-runner}"
mkdir -p "$INSTALL_DIR/workspaces"
INSTALL_DIR="$(cd "$INSTALL_DIR" && pwd)"
RUNNER="$INSTALL_DIR/devmind-agent-runner-go"
ARCHIVE="$INSTALL_DIR/runner-package.tar.gz"
STAGE="$INSTALL_DIR/.install-$$"
mkdir -p "$STAGE"
cleanup() { rm -rf "$STAGE" "$ARCHIVE"; }
trap cleanup EXIT

# CA 就绪：显式 --ca-file 优先，其次平台内置 CA（自签/私有 CA 站点由服务端注入，免手工准备）。
if [ -n "$CA_FILE" ]; then
  CA_FILE="$(cd "$(dirname "$CA_FILE")" && pwd)/$(basename "$CA_FILE")"
  [ -f "$CA_FILE" ] || { echo "[install] CA 文件不存在: $CA_FILE" >&2; exit 1; }
  cp "$CA_FILE" "$INSTALL_DIR/ca.pem"
  chmod 0600 "$INSTALL_DIR/ca.pem"
  echo '[install] 使用显式 CA(--ca-file)'
elif [ -n "$CA_B64" ]; then
  if ! printf '%s' "$CA_B64" | base64 -d > "$INSTALL_DIR/ca.pem"; then
    echo '[install] 内置 CA 解码失败' >&2
    exit 1
  fi
  chmod 0600 "$INSTALL_DIR/ca.pem"
  echo '[install] 已写入平台内置 CA(ca.pem)'
fi
CURL_CA=()
if [ -f "$INSTALL_DIR/ca.pem" ]; then
  CURL_CA=(--cacert "$INSTALL_DIR/ca.pem")
fi
echo "[install] 下载 Go runner ($ARCH)..."
if ! curl -fSL "${CURL_CA[@]}" -o "$ARCHIVE" \
    "%DOWNLOAD_URL%?type=GO&os=linux&arch=$ARCH&token=$TOKEN"; then
  echo '[install] 下载失败:请确认对应平台 Go 包已上传;自签/私有 CA 站点请用 --ca-file <ca.pem>' >&2
  exit 1
fi
# 只解出固定根目录二进制;服务端也已拒绝链接、穿越和平台不匹配包。
tar -xzf "$ARCHIVE" -C "$STAGE" devmind-agent-runner-go
[ -f "$STAGE/devmind-agent-runner-go" ] || { echo '[install] 发布包缺少 runner 二进制' >&2; exit 1; }
chmod 0755 "$STAGE/devmind-agent-runner-go"
mv -f "$STAGE/devmind-agent-runner-go" "$RUNNER"

if [ -f "$INSTALL_DIR/ca.pem" ]; then
  CA_JSON='  "caFile": "ca.pem",'
else
  CA_JSON=''
fi
printf '%s' "$TOKEN" > "$INSTALL_DIR/runner.token"
chmod 0600 "$INSTALL_DIR/runner.token"
case "$CLAUDE_PATH" in
  *$'\\r'*|*$'\\n'*) echo '[install] claudePath 不能包含换行' >&2; exit 1 ;;
esac
CLAUDE_JSON="$(printf '%s' "$CLAUDE_PATH" | sed -e 's/\\\\/\\\\\\\\/g' -e 's/"/\\\\"/g')"
cat > "$INSTALL_DIR/runner.json" <<EOF
{
  "serverUrl": "%SERVER_URL%",
  "workspaceRoot": "workspaces",
  "worklogRoot": "worklog",
  "claudePath": "$CLAUDE_JSON",
  "claudeConfigDir": "claude-config",
  "tokenFile": "runner.token",
  "logFile": "logs/runner.log",
$CA_JSON
  "maxConcurrent": 4
}
EOF

start_background() {
  echo '[install] 后台启动 Go runner(日志 logs/runner.log)...'
  nohup "$RUNNER" -config "$INSTALL_DIR/runner.json" >> "$INSTALL_DIR/runner.console.log" 2>&1 &
  echo $! > "$INSTALL_DIR/runner.pid"
  echo "[install] 完成(后台模式):pid=$(cat "$INSTALL_DIR/runner.pid"),目录 $INSTALL_DIR"
}

install_service() {
  local sudo=""
  if [ "$(id -u)" != 0 ]; then
    if command -v sudo >/dev/null 2>&1; then sudo="sudo"; else return 1; fi
  fi
  echo '[install] 注册 systemd 服务 devmind-agent...'
  $sudo tee /etc/systemd/system/devmind-agent.service >/dev/null <<EOF
[Unit]
Description=Dev-Mind Go agent runner (CAP-121 executor)
After=network.target

[Service]
Type=simple
WorkingDirectory=$INSTALL_DIR
Environment=DEVMIND_RUNNER_SERVICE_NAME=devmind-agent
ExecStart="$RUNNER" -config "$INSTALL_DIR/runner.json"
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF
  $sudo systemctl daemon-reload
  $sudo systemctl enable devmind-agent
  $sudo systemctl restart devmind-agent
  echo "[install] 完成(服务模式):systemctl status devmind-agent 查看,目录 $INSTALL_DIR"
}

if [ "$NO_SERVICE" = 0 ] && command -v systemctl >/dev/null 2>&1; then
  if ! install_service; then
    echo '[install] 警告:无 root/sudo 权限,无法注册系统服务,降级为后台启动' >&2
    start_background
  fi
else
  if [ "$NO_SERVICE" = 0 ]; then echo '[install] 未检测到 systemd,采用后台启动'; fi
  start_background
fi
echo '[install] 到平台「Agent 节点」页确认节点已 ONLINE'
""";
    }
}
