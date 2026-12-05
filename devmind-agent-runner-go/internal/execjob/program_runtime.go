package execjob

import (
	"context"
	"errors"
	"os"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"time"
)

var (
	javaVersion  = regexp.MustCompile(`version "([^"]+)"`)
	cliVersion   = regexp.MustCompile(`(?:^|\s)v?([0-9]+(?:\.[0-9]+)+)`)
	versionParts = regexp.MustCompile(`^([0-9]+)(?:\.([0-9]+))?(?:\.([0-9]+))?`)
)

// CheckProgramRuntime probes the configured runner environment. A frame can
// provide child variables but cannot select the executable used for probing.
func CheckProgramRuntime(ctx context.Context, manifest ProgramManifest, values map[string]string) error {
	key := strings.ToLower(manifest.Runtime)
	flag, pattern := "--version", cliVersion
	switch key {
	case "java":
		flag, pattern = "-version", javaVersion
	case "node", "python":
	default:
		return nil
	}
	for name, value := range values {
		changesPath := strings.EqualFold(name, "PATH") && value != os.Getenv("PATH")
		changesJavaHome := key == "java" && strings.EqualFold(name, "JAVA_HOME") && value != os.Getenv("JAVA_HOME")
		if changesPath || changesJavaHome {
			return errors.New("[toolchain] test program runtime overrides require node-side configuration")
		}
	}
	executable, err := exec.LookPath(key)
	if err != nil && key == "python" {
		executable, err = exec.LookPath("python3")
	}
	if err != nil || strings.HasSuffix(strings.ToLower(executable), ".bat") || strings.HasSuffix(strings.ToLower(executable), ".cmd") {
		return errors.New("[toolchain] test program runtime is unavailable: " + key)
	}
	probe, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	var version string
	// stdout and stderr are delivered by separate copy goroutines.
	versions := make(chan string, 1)
	code, err := runStep(probe, "", executable, []string{flag}, nil, func(_, line string) {
		if match := pattern.FindStringSubmatch(line); match != nil {
			select {
			case versions <- match[1]:
			default:
			}
		}
	})
	select {
	case version = <-versions:
	default:
	}
	if err != nil || code != 0 || version == "" {
		return errors.New("[toolchain] could not detect test program runtime version: " + key)
	}
	if !satisfiesProgramVersion(version, manifest.RuntimeVersion) {
		return errors.New("[toolchain] detected " + key + " " + version + " does not satisfy the test program runtime version")
	}
	return nil
}

func satisfiesProgramVersion(actual, constraint string) bool {
	constraint = strings.TrimSpace(constraint)
	if constraint == "" {
		return true
	}
	minimum := strings.HasPrefix(constraint, ">")
	inclusive := strings.HasPrefix(constraint, ">=")
	wanted := strings.TrimSpace(strings.TrimPrefix(strings.TrimPrefix(constraint, ">"), "="))
	a, w := versionParts.FindStringSubmatch(actual), versionParts.FindStringSubmatch(wanted)
	if a == nil || w == nil {
		return strings.HasPrefix(actual, wanted)
	}
	for i := 1; i < len(a); i++ {
		got, _ := strconv.ParseUint(a[i], 10, 64)
		need, _ := strconv.ParseUint(w[i], 10, 64)
		if got != need {
			return minimum && got > need
		}
	}
	return !minimum || inclusive
}
