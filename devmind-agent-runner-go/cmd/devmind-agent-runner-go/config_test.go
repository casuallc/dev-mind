package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestToolchainSettingsDefaultsAndPaths(t *testing.T) {
	path := filepath.Join(t.TempDir(), "runner.json")
	for _, tc := range []struct {
		name, json string
		refresh    int
		invalid    bool
	}{
		{"default refresh", `{"toolchainPaths":{"java":"tools/bin"}}`, 10, false},
		{"disabled refresh", `{"toolchainPaths":{"java":"tools/bin"},"toolchainRefreshMinutes":0}`, 0, false},
		{"unknown toolchain", `{"toolchainPaths":{"other":"tools/bin"}}`, 0, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			if err := os.WriteFile(path, []byte(tc.json), 0600); err != nil {
				t.Fatal(err)
			}
			cfg, err := readSettings(path)
			if tc.invalid {
				if err == nil {
					t.Fatal("unsupported toolchain key accepted")
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			wantPath := filepath.Join(filepath.Dir(path), "tools", "bin")
			if cfg.ToolchainPaths["java"] != wantPath || cfg.ToolchainRefreshMinutes != tc.refresh {
				t.Errorf("got path %q and refresh %d, want %q and %d",
					cfg.ToolchainPaths["java"], cfg.ToolchainRefreshMinutes, wantPath, tc.refresh)
			}
		})
	}
}
