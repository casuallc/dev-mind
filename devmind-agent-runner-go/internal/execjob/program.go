package execjob

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/transfer"
)

const (
	ProgramKind     = "test-program"
	programManifest = ".devmind-program.json"
	programInput    = ".devmind/input.json"
	programResult   = ".devmind/result.json"
	programFiles    = "artifacts"
	programInputEnv = "DEVMIND_PROGRAM_INPUT_B64"

	programJSONLimit    = 1 << 20
	programEntryLimit   = 5000
	programFileLimit    = 256 << 20
	programArchiveLimit = 1 << 30
)

type ProgramManifest struct {
	ContractVersion string
	Name            string
	Version         string
	Runtime         string
	RuntimeVersion  string
	Entrypoint      string
	TargetOS        string
	TargetArch      string
}

func ProgramBundlePath(id string) (string, error) {
	n, err := strconv.ParseInt(id, 10, 64)
	if err != nil || n <= 0 || strconv.FormatInt(n, 10) != id {
		return "", errors.New("invalid test program asset identifier")
	}
	return "/api/agent/test-program/assets/" + id + "/bundle", nil
}

func MaterializeProgram(ctx context.Context, client *transfer.Client, scratch, root *os.Root, endpoint string) (ProgramManifest, error) {
	archive, err := scratch.OpenFile("program.zip", os.O_RDWR|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return ProgramManifest{}, errors.New("could not create temporary program archive")
	}
	defer scratch.Remove("program.zip")
	defer archive.Close()
	size, err := client.DownloadWithChecksum(ctx, endpoint, programArchiveLimit, 180*time.Second, archive)
	if err != nil {
		return ProgramManifest{}, err
	}
	return extractProgram(ctx, root, archive, size)
}

func extractProgram(ctx context.Context, root *os.Root, data io.ReaderAt, size int64) (ProgramManifest, error) {
	var manifest ProgramManifest
	reader, err := zip.NewReader(data, size)
	if err != nil || len(reader.File) == 0 || len(reader.File) > programEntryLimit {
		return manifest, errors.New("invalid test program ZIP archive")
	}
	type entry struct {
		name string
		file *zip.File
	}
	entries := make([]entry, 0, len(reader.File))
	files := make(map[string]entry, len(reader.File))
	var total uint64
	for _, file := range reader.File {
		name := strings.TrimSuffix(strings.ReplaceAll(file.Name, `\`, "/"), "/")
		key := strings.ToLower(name)
		if !programPath(name) || (!file.Mode().IsRegular() && !file.Mode().IsDir()) ||
			files[key].file != nil || key == programInput || key == programResult {
			return manifest, errors.New("invalid or duplicate test program ZIP entry")
		}
		if file.UncompressedSize64 > programFileLimit || file.UncompressedSize64 > programArchiveLimit-total {
			return manifest, errors.New("test program ZIP exceeds extraction limits")
		}
		total += file.UncompressedSize64
		item := entry{name, file}
		files[key] = item
		entries = append(entries, item)
	}
	meta := files[programManifest]
	var body bytes.Buffer
	if meta.name != programManifest || !meta.file.Mode().IsRegular() {
		return manifest, errors.New("missing test program manifest")
	}
	if _, err := copyZIPEntry(meta.file, &body, programJSONLimit); err != nil || json.Unmarshal(body.Bytes(), &manifest) != nil {
		return manifest, errors.New("invalid test program manifest")
	}
	manifest.Entrypoint = strings.ReplaceAll(strings.TrimSpace(manifest.Entrypoint), `\`, "/")
	if err := manifest.validate(); err != nil {
		return manifest, err
	}
	main := files[strings.ToLower(manifest.Entrypoint)]
	if main.name != manifest.Entrypoint || !main.file.Mode().IsRegular() {
		return manifest, errors.New("missing test program entrypoint")
	}
	for _, item := range entries {
		if err := ctx.Err(); err != nil {
			return manifest, err
		}
		if err := extractProgramEntry(root, item.name, item.file); err != nil {
			return manifest, errors.New("could not extract test program ZIP entry")
		}
	}
	return manifest, nil
}

func extractProgramEntry(root *os.Root, name string, file *zip.File) error {
	if file.Mode().IsDir() {
		return root.MkdirAll(filepath.FromSlash(name), 0700)
	}
	if err := root.MkdirAll(filepath.FromSlash(path.Dir(name)), 0700); err != nil {
		return err
	}
	mode := 0600 | (file.Mode().Perm() & 0100)
	out, err := root.OpenFile(filepath.FromSlash(name), os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	_, err = copyZIPEntry(file, out, programFileLimit)
	return errors.Join(err, out.Close())
}

func programPath(name string) bool {
	for _, part := range strings.Split(name, "/") {
		if !labFileName(part) {
			return false
		}
	}
	return true
}

func (m *ProgramManifest) validate() error {
	extension := strings.ToLower(path.Ext(m.Entrypoint))
	if strings.TrimSpace(m.ContractVersion) != "1" || strings.TrimSpace(m.Name) == "" || strings.TrimSpace(m.Version) == "" ||
		!programPath(m.Entrypoint) || strings.Contains(m.Entrypoint, "..") || strings.HasPrefix(m.Entrypoint, "~") ||
		(extension != ".sh" && extension != ".bash") {
		return errors.New("invalid test program manifest fields")
	}
	m.Runtime = strings.ToUpper(strings.TrimSpace(m.Runtime))
	switch m.Runtime {
	case "JAVA", "NATIVE", "NODE", "PYTHON", "SHELL":
	default:
		return errors.New("invalid test program runtime")
	}
	nodeOS := strings.ToUpper(runtime.GOOS)
	if runtime.GOOS == "darwin" {
		nodeOS = "MACOS"
	}
	nodeArch := strings.ToUpper(runtime.GOARCH)
	if runtime.GOARCH == "amd64" {
		nodeArch = "X86_64"
	}
	switch strings.ToUpper(strings.TrimSpace(m.TargetOS)) {
	case "MAC", "OSX", "DARWIN":
		m.TargetOS = "MACOS"
	}
	switch strings.ToUpper(strings.TrimSpace(m.TargetArch)) {
	case "AMD64", "X64":
		m.TargetArch = "X86_64"
	case "AARCH64":
		m.TargetArch = "ARM64"
	}
	if !matchesProgramTarget(m.TargetOS, nodeOS) || !matchesProgramTarget(m.TargetArch, nodeArch) {
		return errors.New("[toolchain] test program target does not match the runner OS or architecture")
	}
	return nil
}

func matchesProgramTarget(target, node string) bool {
	target = strings.ReplaceAll(strings.ToUpper(strings.TrimSpace(target)), "-", "_")
	return target == "" || target == "ANY" || target == node
}

func PrepareProgramInput(root *os.Root, values map[string]string) ([]string, error) {
	b64 := strings.TrimRight(values[programInputEnv], "=")
	if b64 == "" || base64.RawStdEncoding.DecodedLen(len(b64)) > programJSONLimit {
		return nil, errors.New("missing or oversized test program input")
	}
	encoded := values[programInputEnv]
	if !strings.Contains(encoded, "=") {
		encoded += strings.Repeat("=", (4-len(encoded)%4)%4)
	}
	input, err := base64.StdEncoding.DecodeString(encoded)
	if err != nil || len(input) == 0 || len(input) > programJSONLimit {
		return nil, errors.New("invalid test program input")
	}
	overrides := map[string]string{
		"DEVMIND_INPUT":     filepath.Join(root.Name(), programInput),
		"DEVMIND_RESULT":    filepath.Join(root.Name(), programResult),
		"DEVMIND_ARTIFACTS": filepath.Join(root.Name(), programFiles),
	}
	env := make(map[string]string, len(values)+len(overrides))
	for k, v := range values {
		switch strings.ToUpper(k) {
		case "PATH", "JAVA_HOME":
			k = strings.ToUpper(k)
			if prior, ok := env[k]; ok && prior != v {
				return nil, errors.New("[toolchain] conflicting test program runtime environment variables")
			}
		}
		if _, reserved := overrides[strings.ToUpper(k)]; !reserved && !strings.EqualFold(k, programInputEnv) {
			env[k] = v
		}
	}
	for k, v := range overrides {
		env[k] = v
	}
	if err := root.MkdirAll(filepath.FromSlash(path.Dir(programInput)), 0700); err != nil {
		return nil, errors.New("could not create test program input directory")
	}
	if err := root.MkdirAll(programFiles, 0700); err != nil {
		return nil, errors.New("could not create test program artifact directory")
	}
	if err := root.WriteFile(filepath.FromSlash(programInput), input, 0400); err != nil {
		return nil, errors.New("could not write test program input")
	}
	return Environment(env)
}
