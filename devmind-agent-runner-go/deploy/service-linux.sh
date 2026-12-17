#!/usr/bin/env bash
set -euo pipefail

home_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
service=devmind-agent-runner-go.service
unit="/etc/systemd/system/$service"
marker="# Managed by devmind-agent-runner-go"
runner="$home_dir/devmind-agent-runner-go"
config="$home_dir/runner.json"

fail() { printf '%s\n' "$*" >&2; exit 1; }

quote_unit() {
    local value="$1"
    [[ "$value" != *$'\n'* && "$value" != *$'\r'* ]] || fail 'Service directory must be on one line'
    value="${value//%/%%}"
    value="${value//\\/\\\\}"
    value="${value//\"/\\\"}"
    printf '"%s"' "$value"
}

# systemd 230 起 ExecStart 才支持 ":" 前缀（禁用环境变量替换）。
# 更老的版本（如 CentOS 7 的 219）会把整个 ExecStart 判为非法而拒绝加载。
supports_exec_colon_prefix() {
    local version
    version="$(systemctl --version 2>/dev/null | awk 'NR == 1 {print $2}')" || version=""
    [[ "$version" =~ ^[0-9]+$ && "$version" -ge 230 ]]
}

render() {
    local user="${1:-}"
    [[ "$user" =~ ^[a-zA-Z_][a-zA-Z0-9_.-]*$ ]] || fail 'Specify a service account'
    local executable configuration prefix=""
    if supports_exec_colon_prefix; then
        prefix=":"
    fi
    executable="$(quote_unit "$prefix$runner")"
    if [[ -z "$prefix" ]]; then
        # 无 ":" 前缀时 systemd 仍做环境变量替换，转义字面 $
        executable="${executable//\$/\$\$}"
    fi
    configuration="$(quote_unit "$config")"
    cat <<EOF
$marker
[Unit]
Description=DevMind Go Agent Runner
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=$user
Environment=DEVMIND_RUNNER_SERVICE_NAME=%n
ExecStart=$executable -config $configuration
Restart=on-failure
RestartSec=5
TimeoutStopSec=20
UMask=0077

[Install]
WantedBy=multi-user.target
EOF
}

owned_unit() {
    [[ -f "$unit" ]] && grep -Fxq -- "$marker" "$unit"
}

case "${1:-}" in
    render)
        render "${2:-}"
        ;;
    install)
        [[ "$(uname -s)" == Linux && "$EUID" == 0 ]] || fail 'Run install as root on Linux'
        [[ ! -e "$unit" && ! -L "$unit" ]] || fail "Service already installed at $unit"
        user="${2:-}"
        id "$user" >/dev/null 2>&1 || fail 'Specify an existing service account'
        staged="$(mktemp)"
        trap 'rm -f -- "$staged"' EXIT
        render "$user" > "$staged"
        runuser -u "$user" -- env -u DEVMIND_RUNNER_TOKEN "$runner" -config "$config" -check-config
        install -m 0644 -- "$staged" "$unit"
        systemctl daemon-reload
        systemctl enable --now "$service"
        ;;
    uninstall)
        [[ "$(uname -s)" == Linux && "$EUID" == 0 ]] || fail 'Run uninstall as root on Linux'
        owned_unit || fail "No managed unit at $unit"
        systemctl disable --now "$service"
        rm -- "$unit"
        systemctl daemon-reload
        ;;
    start|stop|restart|status)
        owned_unit || fail "No managed unit at $unit"
        exec systemctl "$1" "$service"
        ;;
    logs)
        owned_unit || fail "No managed unit at $unit"
        exec journalctl -u "$service" -f
        ;;
    *)
        fail "Usage: $0 {install USER|render USER|start|stop|restart|status|logs|uninstall}"
        ;;
esac
