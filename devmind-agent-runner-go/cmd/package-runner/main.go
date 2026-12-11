package main

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"crypto/sha256"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
)

const binary = "devmind-agent-runner-go"

var targets = []string{"linux/amd64", "linux/arm64", "windows/amd64", "windows/arm64", "darwin/amd64", "darwin/arm64"}
var releaseVersion = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9._+-]{0,63}$`)

func main() {
	version := flag.String("version", "", "version embedded in the runner and filenames")
	output := flag.String("output", "../tmp/go-runner/release", "release output directory")
	target := flag.String("target", "all", "all or a supported GOOS/GOARCH, e.g. linux/amd64")
	flag.Parse()
	if err := build(*version, *output, *target); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func build(version, output, target string) error {
	if !releaseVersion.MatchString(version) {
		return errors.New("supply -version, e.g. v0.1.0")
	}
	if _, err := os.Stat(filepath.Join("deploy", "runner.example.json")); err != nil {
		return errors.New("run package-runner from the Go runner module root")
	}
	selected := targets
	if target != "all" {
		selected = nil
		for _, supported := range targets {
			if target == supported {
				selected = []string{target}
			}
		}
		if len(selected) == 0 {
			return fmt.Errorf("unsupported target %q", target)
		}
	}
	if err := os.MkdirAll(output, 0755); err != nil {
		return err
	}
	stage, err := os.MkdirTemp(output, ".package-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(stage)

	goExe := filepath.Join(runtime.GOROOT(), "bin", "go")
	if runtime.GOOS == "windows" {
		goExe += ".exe"
	}
	common := []entry{
		{"README.md", "README.md", 0644},
		{"runner.example.json", "deploy/runner.example.json", 0644},
		{"LICENSE", "../LICENSE", 0644},
		{"licenses/go.txt", filepath.Join(runtime.GOROOT(), "LICENSE"), 0644},
	}
	for _, project := range []struct{ module, filename string }{
		{"github.com/gorilla/websocket", "gorilla-websocket.txt"}, {"golang.org/x/sys", "golang-x-sys.txt"},
	} {
		if out, err := exec.Command(goExe, "mod", "download", project.module).CombinedOutput(); err != nil {
			return fmt.Errorf("download %s: %w: %s", project.module, err, out)
		}
		dir, err := exec.Command(goExe, "list", "-m", "-f", "{{.Dir}}", project.module).Output()
		if err != nil {
			return fmt.Errorf("resolve license for %s: %w", project.module, err)
		}
		common = append(common, entry{"licenses/" + project.filename, filepath.Join(strings.TrimSpace(string(dir)), "LICENSE"), 0644})
	}

	var sums strings.Builder
	var releases []string
	for _, platform := range selected {
		goos, arch, _ := strings.Cut(platform, "/")
		name, archiveExt, script := binary, ".tar.gz", "service-linux.sh"
		switch goos {
		case "windows":
			name, archiveExt, script = binary+".exe", ".zip", "service-windows.ps1"
		case "darwin":
			script = "service-macos.sh"
		}
		built := filepath.Join(stage, name)
		cmd := exec.Command(goExe, "build", "-trimpath", "-buildvcs=false",
			"-ldflags=-s -w -X main.version="+version, "-o", built, "./cmd/"+binary)
		cmd.Env = append(os.Environ(), "GOOS="+goos, "GOARCH="+arch, "CGO_ENABLED=0")
		cmd.Stdout, cmd.Stderr = os.Stdout, os.Stderr
		fmt.Println("Building", platform)
		if err := cmd.Run(); err != nil {
			return fmt.Errorf("build %s: %w", platform, err)
		}
		archive := fmt.Sprintf("%s-%s-%s-%s%s", binary, version, goos, arch, archiveExt)
		path := filepath.Join(stage, archive)
		files := append(common, entry{name, built, 0755}, entry{script, filepath.Join("deploy", script), 0755})
		if err := compress(path, files); err != nil {
			return fmt.Errorf("archive %s: %w", platform, err)
		}
		file, err := os.Open(path)
		if err != nil {
			return err
		}
		hash := sha256.New()
		_, err = io.Copy(hash, file)
		file.Close()
		if err != nil {
			return err
		}
		fmt.Fprintf(&sums, "%x  %s\n", hash.Sum(nil), archive)
		releases = append(releases, archive)
	}
	sumFile := "SHA256SUMS-" + version + ".txt"
	if target != "all" {
		sumFile = "SHA256SUMS-" + version + "-" + strings.ReplaceAll(target, "/", "-") + ".txt"
	}
	if err := os.WriteFile(filepath.Join(stage, sumFile), []byte(sums.String()), 0644); err != nil {
		return err
	}
	if target == "all" {
		bundleName := fmt.Sprintf("%s-%s-all.zip", binary, version)
		entries := make([]entry, 0, len(releases)+1)
		for _, name := range releases {
			entries = append(entries, entry{name, filepath.Join(stage, name), 0644})
		}
		entries = append(entries, entry{sumFile, filepath.Join(stage, sumFile), 0644})
		if err := compress(filepath.Join(stage, bundleName), entries); err != nil {
			return fmt.Errorf("archive all-platform bundle: %w", err)
		}
		releases = append(releases, bundleName)
	}
	for _, name := range append(releases, sumFile) {
		if err := os.Rename(filepath.Join(stage, name), filepath.Join(output, name)); err != nil {
			return err
		}
	}
	fmt.Println("Release files:", output)
	return nil
}

type entry struct {
	name, path string
	mode       os.FileMode
}

func compress(path string, entries []entry) (err error) {
	file, err := os.Create(path)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, file.Close()) }()
	if strings.HasSuffix(path, ".zip") {
		archive := zip.NewWriter(file)
		defer func() { err = errors.Join(err, archive.Close()) }()
		for _, item := range entries {
			header := &zip.FileHeader{Name: item.name, Method: zip.Deflate}
			header.SetMode(item.mode)
			writer, err := archive.CreateHeader(header)
			if err != nil {
				return err
			}
			if err := copyEntry(writer, item.path); err != nil {
				return err
			}
		}
		return nil
	}
	packed := gzip.NewWriter(file)
	defer func() { err = errors.Join(err, packed.Close()) }()
	archive := tar.NewWriter(packed)
	defer func() { err = errors.Join(err, archive.Close()) }()
	for _, item := range entries {
		info, err := os.Stat(item.path)
		if err != nil {
			return err
		}
		if err := archive.WriteHeader(&tar.Header{Name: item.name, Mode: int64(item.mode), Size: info.Size()}); err != nil {
			return err
		}
		if err := copyEntry(archive, item.path); err != nil {
			return err
		}
	}
	return nil
}

func copyEntry(w io.Writer, path string) error {
	file, err := os.Open(path)
	if err != nil {
		return err
	}
	defer file.Close()
	_, err = io.Copy(w, file)
	return err
}
