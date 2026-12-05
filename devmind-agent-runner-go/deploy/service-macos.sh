#!/usr/bin/env bash
set -euo pipefail

home_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
label=cn.devmind.agent-runner-go
domain="gui/$(id -u)"
target="$domain/$label"
plist="$HOME/Library/LaunchAgents/$label.plist"
logs="$home_dir/logs"
runner="$home_dir/devmind-agent-runner-go"
config="$home_dir/runner.json"

fail() { printf '%s\n' "$*" >&2; exit 1; }

xml_escape() {
    printf '%s' "$1" | sed -e 's/\&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g'
}

render() {
    cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key><string>$label</string>
    <key>ProgramArguments</key>
    <array>
        <string>$(xml_escape "$runner")</string>
        <string>-config</string>
        <string>$(xml_escape "$config")</string>
    </array>
    <key>EnvironmentVariables</key>
    <dict>
        <key>DEVMIND_RUNNER_SERVICE_NAME</key><string>$label</string>
    </dict>
    <key>WorkingDirectory</key><string>$(xml_escape "$home_dir")</string>
    <key>RunAtLoad</key><true/>
    <key>KeepAlive</key><true/>
    <key>ThrottleInterval</key><integer>5</integer>
    <key>StandardOutPath</key><string>$(xml_escape "$logs/runner.log")</string>
    <key>StandardErrorPath</key><string>$(xml_escape "$logs/runner.log")</string>
</dict>
</plist>
EOF
}

if [[ "${1:-}" != render ]]; then
    [[ "$(uname -s)" == Darwin && "$EUID" != 0 ]] || fail 'Run as the logged-in user on macOS'
fi

installed() {
    [[ -f "$plist" ]] || fail "No LaunchAgent at $plist"
    grep -Fq -- "<string>$(xml_escape "$runner")</string>" "$plist" ||
        fail "LaunchAgent at $plist belongs to a different runner directory"
}
loaded() { launchctl print "$target" >/dev/null 2>&1; }

case "${1:-}" in
    render)
        render
        ;;
    install)
        [[ ! -e "$plist" && ! -L "$plist" ]] || fail "LaunchAgent already exists at $plist"
        (unset DEVMIND_RUNNER_TOKEN; "$runner" -config "$config" -check-config)
        umask 077
        mkdir -p -- "$(dirname -- "$plist")" "$logs"
        staged="$(mktemp "$plist.XXXXXX")"
        trap 'rm -f -- "$staged"' EXIT
        render > "$staged"
        plutil -lint "$staged"
        mv -- "$staged" "$plist"
        if ! launchctl bootstrap "$domain" "$plist"; then
            rm -- "$plist"
            fail 'Could not load the LaunchAgent in the current GUI session'
        fi
        ;;
    start)
        installed
        if ! loaded; then launchctl bootstrap "$domain" "$plist"; fi
        ;;
    stop)
        installed
        if loaded; then launchctl bootout "$target"; fi
        ;;
    restart)
        installed
        if loaded; then launchctl bootout "$target"; fi
        launchctl bootstrap "$domain" "$plist"
        ;;
    status)
        installed
        exec launchctl print "$target"
        ;;
    logs)
        installed
        exec tail -f "$logs/runner.log"
        ;;
    uninstall)
        installed
        if loaded; then launchctl bootout "$target"; fi
        rm -- "$plist"
        ;;
    *)
        fail "Usage: $0 {install|render|start|stop|restart|status|logs|uninstall}"
        ;;
esac
