package execjob

import (
	"context"
	"errors"
	"regexp"
	"strconv"
	"strings"

	"devmind-agent-runner-go/internal/toolchain"
)

var versionParts = regexp.MustCompile(`^([0-9]+)(?:\.([0-9]+))?(?:\.([0-9]+))?`)

func CheckProgramRuntime(ctx context.Context, manifest ProgramManifest, values map[string]string, detector toolchain.Detector) error {
	key := strings.ToLower(manifest.Runtime)
	switch key {
	case "java", "node", "python":
	default:
		return nil
	}
	version := detector.DetectRuntime(ctx, key, values)
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if version == "" {
		return errors.New("[toolchain] could not detect test program runtime " + key + ". Check the effective PATH and toolchainPaths configured on this node")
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
