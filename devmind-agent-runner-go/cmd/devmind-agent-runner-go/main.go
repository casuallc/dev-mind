package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"

	"devmind-agent-runner-go/internal/runner"
	"devmind-agent-runner-go/internal/upgrade"
)

var version = "go-preview"

func main() {
	if err := run(); err != nil {
		log.Print(err)
		os.Exit(1)
	}
}

func run() error {
	cli := defaultSettings()
	configPath := flag.String("config", "", "optional JSON configuration file")
	service := flag.String("service", "", "Windows service name, supplied by the installer")
	flag.StringVar(&cli.ServerURL, "server-url", "", "DevMind WebSocket URL")
	flag.StringVar(&cli.WorkspaceRoot, "workspace-root", "", "dedicated workspace directory")
	flag.StringVar(&cli.WorklogRoot, "worklog-root", "", "worklog draft root (defaults to ~/worklog)")
	flag.StringVar(&cli.ClaudePath, "claude-path", "claude", "Claude CLI executable")
	flag.StringVar(&cli.ClaudeConfigDir, "claude-config-dir", "", "Claude CLI configuration directory")
	flag.StringVar(&cli.TokenFile, "token-file", "", "file containing the node token")
	flag.StringVar(&cli.CAFile, "ca-file", "", "PEM certificate bundle for this wss endpoint")
	flag.StringVar(&cli.LogFile, "log-file", "", "append logs to a file")
	flag.IntVar(&cli.MaxConcurrent, "max-concurrent", 2, "maximum concurrent Claude processes (1–16)")
	showVersion := flag.Bool("version", false, "print version and exit")
	check := flag.Bool("check-config", false, "validate configuration without connecting")
	applyUpgrade := flag.String("apply-upgrade", "", "internal: staged binary for the independent upgrade helper")
	upgradeTarget := flag.String("upgrade-target", "", "internal: runner binary to replace")
	upgradePID := flag.Int("upgrade-pid", 0, "internal: old runner process ID")
	upgradeMode := flag.String("upgrade-mode", "process", "internal: process, windows-service, systemd or launchd")
	upgradeService := flag.String("upgrade-service", "", "internal: managed service name")
	upgradeLog := flag.String("upgrade-log", "", "internal: upgrade helper log path")
	flag.Parse()
	if *showVersion {
		fmt.Println(version)
		return nil
	}
	if *applyUpgrade != "" {
		return upgrade.Apply(upgrade.ApplyOptions{Staged: *applyUpgrade, Target: *upgradeTarget, PID: *upgradePID,
			Mode: *upgradeMode, ServiceName: *upgradeService, LogPath: *upgradeLog, Args: flag.Args()})
	}
	if flag.NArg() > 0 {
		return errors.New("unexpected positional arguments")
	}

	cfg := cli
	if *configPath != "" {
		var err error
		cfg, err = readSettings(*configPath)
		if err != nil {
			return err
		}
		flag.Visit(func(f *flag.Flag) {
			switch f.Name {
			case "server-url":
				cfg.ServerURL = cli.ServerURL
			case "workspace-root":
				cfg.WorkspaceRoot = cli.WorkspaceRoot
			case "worklog-root":
				cfg.WorklogRoot = cli.WorklogRoot
			case "claude-path":
				cfg.ClaudePath = cli.ClaudePath
			case "claude-config-dir":
				cfg.ClaudeConfigDir = cli.ClaudeConfigDir
			case "token-file":
				cfg.TokenFile = cli.TokenFile
			case "ca-file":
				cfg.CAFile = cli.CAFile
			case "log-file":
				cfg.LogFile = cli.LogFile
			case "max-concurrent":
				cfg.MaxConcurrent = cli.MaxConcurrent
			}
		})
	}
	if cfg.LogFile != "" && !*check {
		if err := os.MkdirAll(filepath.Dir(cfg.LogFile), 0700); err != nil {
			return fmt.Errorf("create log directory: %w", err)
		}
		file, err := os.OpenFile(cfg.LogFile, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
		if err != nil {
			return fmt.Errorf("open log file: %w", err)
		}
		defer file.Close()
		defer log.SetOutput(os.Stderr)
		log.SetOutput(file)
		// Keep reporting startup failures to the service log before closing it.
		if err := runConfigured(cfg, *service, false); err != nil {
			log.Print(err)
			return err
		}
		return nil
	}
	return runConfigured(cfg, *service, *check)
}

func runConfigured(cfg settings, service string, check bool) error {
	opts, err := cfg.options()
	if err != nil {
		return err
	}
	if check {
		fmt.Println("configuration OK")
		return nil
	}
	opts.WindowsService = service
	opts.Executable = os.Args[0]
	opts.Args = append([]string(nil), os.Args[1:]...)
	start := func(ctx context.Context) error { return runner.Run(ctx, opts) }
	if service != "" {
		return runService(service, start)
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	return start(ctx)
}
