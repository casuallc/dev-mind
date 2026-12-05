package toolchain

import (
	"bytes"
	"context"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/process"
)

type target struct {
	name, flag string
	pattern    *regexp.Regexp
}

var numericVersion = regexp.MustCompile(`(?:^|\s)v?([0-9]+(?:\.[0-9]+)+)`)

var targets = []target{
	{"java", "-version", regexp.MustCompile(`version "([^"]+)"`)},
	{"mvn", "-version", regexp.MustCompile(`Apache Maven (\S+)`)},
	{"node", "--version", numericVersion},
	{"npm", "--version", numericVersion},
	{"docker", "--version", regexp.MustCompile(`Docker version ([^,\s]+)`)},
	{"git", "--version", regexp.MustCompile(`git version (\S+)`)},
	{"python", "--version", numericVersion},
}

func ValidKey(key string) bool {
	return slices.ContainsFunc(targets, func(t target) bool { return t.name == key })
}

// Detector reads node-provisioned executable paths. Paths must be absolute.
type Detector struct {
	Paths map[string]string
}

func (d Detector) Detect(ctx context.Context) map[string]string {
	result := make(map[string]string)
	for _, t := range targets {
		if ctx.Err() != nil {
			break
		}
		if version := d.detect(ctx, t, nil); version != "" {
			result[t.name] = version
		}
	}
	return result
}

func (d Detector) DetectRuntime(ctx context.Context, key string, overlay map[string]string) string {
	for _, t := range targets {
		if t.name == key {
			return d.detect(ctx, t, overlay)
		}
	}
	return ""
}

func (d Detector) detect(ctx context.Context, t target, overlay map[string]string) string {
	probe, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	explicit := d.Paths[t.name]
	if !filepath.IsAbs(explicit) {
		explicit = ""
	}
	if info, err := os.Stat(explicit); err == nil && info.IsDir() {
		explicit = findInPath(explicit, t.name)
	}
	path := os.Getenv("PATH")
	home := os.Getenv("JAVA_HOME")
	if t.name != "java" {
		home = ""
	}
	effectivePath, ok := envOverride(overlay, "PATH", path)
	if !ok {
		return ""
	}
	effectiveHome, ok := envOverride(overlay, "JAVA_HOME", home)
	if t.name == "java" && !ok {
		return ""
	}
	if t.name == "java" && effectiveHome != "" && effectiveHome != home {
		// A supplied JAVA_HOME makes this executable available to the program.
		// Its path must be provisioned or match a runner PATH installation.
		candidate := findInPath(javaBin(effectiveHome), t.name)
		return t.probe(probe, trustedRuntime(candidate, explicit, path, home, t.name))
	}
	if effectivePath != path {
		candidate := findInPath(effectivePath, t.name)
		return t.probe(probe, trustedRuntime(candidate, explicit, path, home, t.name))
	}
	if version := t.probe(probe, explicit); version != "" {
		return version
	}
	if version := t.probe(probe, findInPath(path, t.name)); version != "" {
		return version
	}
	if t.name == "java" {
		return t.probe(probe, findInPath(javaBin(effectiveHome), t.name))
	}
	return ""
}

func envOverride(overlay map[string]string, key, fallback string) (string, bool) {
	found := false
	for name, value := range overlay {
		if !strings.EqualFold(name, key) {
			continue
		}
		if found && fallback != value {
			return "", false
		}
		fallback, found = value, true
	}
	return fallback, true
}

func javaBin(home string) string {
	if !filepath.IsAbs(home) {
		return ""
	}
	return filepath.Join(home, "bin")
}

func findInPath(path, name string) string {
	for _, dir := range filepath.SplitList(path) {
		if !filepath.IsAbs(dir) {
			continue
		}
		if resolved, err := exec.LookPath(filepath.Join(dir, name)); err == nil {
			return resolved
		}
		if name == "python" {
			if resolved, err := exec.LookPath(filepath.Join(dir, "python3")); err == nil {
				return resolved
			}
		}
	}
	return ""
}

func trustedRuntime(candidate, explicit, path, home, name string) string {
	if candidate == "" {
		return ""
	}
	info, err := os.Stat(candidate)
	if err != nil {
		return ""
	}
	dirs := append(filepath.SplitList(path), javaBin(home))
	for _, dir := range dirs {
		executable := findInPath(dir, name)
		if other, err := os.Stat(executable); err == nil && os.SameFile(info, other) {
			return executable
		}
	}
	other, err := os.Stat(explicit)
	if err == nil && os.SameFile(info, other) {
		return explicit
	}
	return ""
}

func (t target) probe(ctx context.Context, executable string) string {
	if executable == "" || ctx.Err() != nil {
		return ""
	}
	cmd := versionCommand(ctx, executable, t.flag)
	if cmd == nil {
		return ""
	}
	cmd.Env = slices.DeleteFunc(cmd.Environ(), func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		return strings.EqualFold(key, "DEVMIND_RUNNER_TOKEN")
	})
	cmd.WaitDelay = time.Second
	var output versionOutput
	cmd.Stdout, cmd.Stderr = &output, &output
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		return ""
	}
	defer release()
	if err := cmd.Start(); err != nil {
		return ""
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return ""
	}
	if cmd.Wait() != nil {
		return ""
	}
	if match := t.pattern.FindStringSubmatch(output.buffer.String()); match != nil {
		return match[1]
	}
	return ""
}

type versionOutput struct{ buffer bytes.Buffer }

func (o *versionOutput) Write(data []byte) (int, error) {
	const limit = 16 << 10
	_, _ = o.buffer.Write(data[:min(len(data), limit-o.buffer.Len())])
	return len(data), nil
}
