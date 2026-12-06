package execjob

import (
	"errors"
	"maps"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
)

var scanPrograms = map[string]string{
	"sca": "dependency-check", "sast": "semgrep", "secrets": "gitleaks",
}

func ValidScanEngine(engine string) bool { return scanPrograms[engine] != "" }

// WithScanPath prepares an environment copy for a configured CAP-66 engine.
func WithScanPath(env, paths map[string]string) (map[string]string, error) {
	engine := strings.TrimSpace(env["DEVMIND_SCAN_ENGINE"])
	if engine == "" {
		return env, nil
	}
	program := scanPrograms[engine]
	if program == "" {
		return nil, errors.New("unsupported scan engine")
	}
	dir := paths[engine]
	if dir == "" {
		path, err := exec.LookPath(program)
		if err != nil {
			return nil, errors.New("scan tool unavailable. Check scanToolPaths for " + engine)
		}
		dir = filepath.Dir(path)
	} else {
		info, err := os.Stat(dir)
		if err != nil || (!info.IsDir() && !info.Mode().IsRegular()) {
			return nil, errors.New("scan tool unavailable. Check scanToolPaths for " + engine)
		}
		if !info.IsDir() {
			dir = filepath.Dir(dir)
		}
	}
	effective := os.Getenv("PATH")
	set := false
	values := maps.Clone(env)
	for key, value := range env {
		if strings.EqualFold(key, "PATH") {
			if set && value != effective {
				return nil, errors.New("conflicting scan PATH overrides")
			}
			set = true
			effective = value
			delete(values, key)
		}
	}
	values["PATH"] = dir
	if effective != "" {
		values["PATH"] += string(os.PathListSeparator) + effective
	}
	return values, nil
}
