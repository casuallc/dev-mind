package toolchain

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"testing"
)

func TestDetectRuntimeNodePathsAndOverlay(t *testing.T) {
	fallback := t.TempDir()
	customHome := t.TempDir()
	customBin := filepath.Join(customHome, "bin")
	if err := os.Mkdir(customBin, 0700); err != nil {
		t.Fatal(err)
	}
	unapproved := t.TempDir()
	writeJavaFixture(t, fallback, "17.0.2")
	writeJavaFixture(t, customBin, "21.0.7")
	writeJavaFixture(t, unapproved, "99.0.0")
	t.Setenv("PATH", fallback)
	t.Setenv("JAVA_HOME", "")
	for _, tc := range []struct {
		name, configured, want string
		overlay                map[string]string
	}{
		{name: "fallback", configured: filepath.Join(fallback, "missing"), want: "17.0.2"},
		{name: "explicit", configured: customBin, want: "21.0.7"},
		{name: "effective PATH", configured: customBin, want: "21.0.7", overlay: map[string]string{"Path": customBin}},
		{name: "effective JAVA_HOME", configured: customBin, want: "21.0.7", overlay: map[string]string{"JAVA_HOME": customHome}},
		{name: "invalid PATH", configured: customBin, overlay: map[string]string{"PATH": t.TempDir()}},
		{name: "unapproved PATH", configured: customBin, overlay: map[string]string{"PATH": unapproved}},
		{name: "ambiguous PATH", configured: customBin, overlay: map[string]string{"PATH": fallback, "Path": customBin}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			detector := Detector{Paths: map[string]string{"java": tc.configured}}
			if got := detector.DetectRuntime(context.Background(), "java", tc.overlay); got != tc.want {
				t.Errorf("probe returned %q, want %q", got, tc.want)
			}
		})
	}
}

func writeJavaFixture(t *testing.T, dir, version string) {
	t.Helper()
	name, script := "java", "#!/bin/sh\nprintf 'openjdk version \"%s\"\\n' '"+version+"' >&2\n"
	if runtime.GOOS == "windows" {
		name, script = "java.cmd", "@echo openjdk version \""+version+"\" 1>&2\r\n"
	}
	if err := os.WriteFile(filepath.Join(dir, name), []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
}
