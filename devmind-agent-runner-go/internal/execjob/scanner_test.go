package execjob

import (
	"os"
	"testing"
)

func TestConfiguredScanPathUsesJobEnvironment(t *testing.T) {
	dir := t.TempDir()
	key := "DEVMIND_SCAN_ENGINE"
	env := map[string]string{key: "sca", "Path": "fixture-existing"}
	got, err := WithScanPath(env, map[string]string{"sca": dir})
	if err != nil || got["PATH"] != dir+string(os.PathListSeparator)+"fixture-existing" || got["Path"] != "" {
		t.Fatalf("scan execution PATH was not prepended: %v %v", got, err)
	}
	if env["Path"] != "fixture-existing" || env["PATH"] != "" {
		t.Fatal("scan path mutated the source frame")
	}
	if _, err := WithScanPath(map[string]string{key: "unsupported"}, nil); err == nil {
		t.Fatal("unknown scan engine was accepted")
	}
}
