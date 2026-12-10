package upgrade

import (
	"archive/tar"
	"archive/zip"
	"compress/gzip"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

const maxArchiveBytes = 512 << 20

// Request is the Go upgrade frame payload. The target fields are checked again
// on the node so a server/UI routing mistake cannot install another platform.
type Request struct {
	Version    string `json:"version"`
	SHA256     string `json:"sha256"`
	SizeBytes  int64  `json:"sizeBytes"`
	Force      bool   `json:"force"`
	RunnerKind string `json:"runnerKind"`
	TargetOS   string `json:"targetOs"`
	TargetArch string `json:"targetArch"`
}

type Client struct {
	Endpoint    *url.URL
	TLSConfig   *tls.Config
	Token       string
	Executable  string
	Args        []string
	ServiceMode string
	ServiceName string

	// Test hooks; nil selects the production operations.
	CheckConfiguration func(context.Context, string, []string) error
	StartProcess       func(*exec.Cmd) error
}

type Update struct {
	client  *Client
	dir     string
	staged  string
	target  string
	helper  string
	logFile *os.File
}

func (c *Client) validate(request Request) error {
	if !strings.EqualFold(request.RunnerKind, "go") || request.TargetOS != runtime.GOOS || request.TargetArch != runtime.GOARCH {
		return fmt.Errorf("upgrade target %s/%s does not match %s/%s", request.TargetOS, request.TargetArch, runtime.GOOS, runtime.GOARCH)
	}
	if request.Version == "" || len(request.Version) > 64 {
		return errors.New("invalid upgrade version")
	}
	if request.SizeBytes <= 0 || request.SizeBytes > maxArchiveBytes {
		return errors.New("invalid upgrade package size")
	}
	_, err := hex.DecodeString(request.SHA256)
	if err != nil || len(request.SHA256) != 64 {
		return errors.New("invalid upgrade SHA-256")
	}
	return nil
}

// Stage downloads and verifies an update without modifying the running binary.
// On any error the temporary directory is removed and the old runner keeps going.
func (c *Client) Stage(ctx context.Context, request Request) (_ *Update, err error) {
	if err := c.validate(request); err != nil {
		return nil, err
	}
	if c.Endpoint == nil || c.Token == "" {
		return nil, errors.New("runner endpoint or token is not configured")
	}
	target := c.Executable
	if target == "" {
		target, err = os.Executable()
		if err != nil {
			return nil, err
		}
	}
	target, err = filepath.Abs(target)
	if err != nil {
		return nil, err
	}
	dir, err := os.MkdirTemp(filepath.Dir(target), ".upgrade-*")
	if err != nil {
		return nil, fmt.Errorf("create upgrade staging directory: %w", err)
	}
	update := &Update{client: c, dir: dir, target: target}
	defer func() {
		if err != nil {
			_ = os.RemoveAll(dir)
		}
	}()
	archivePath := filepath.Join(dir, "package.archive")
	if err = c.download(ctx, request, archivePath); err != nil {
		return nil, err
	}
	extension := ""
	if runtime.GOOS == "windows" {
		extension = ".exe"
	}
	update.staged = filepath.Join(dir, "runner.new"+extension)
	if err = extractBinary(archivePath, update.staged); err != nil {
		return nil, err
	}
	_ = os.Remove(archivePath)
	check := c.CheckConfiguration
	if check == nil {
		check = func(ctx context.Context, binary string, args []string) error {
			return checkConfiguration(ctx, binary, args, c.Token)
		}
	}
	checkCtx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	if err = check(checkCtx, update.staged, c.Args); err != nil {
		return nil, fmt.Errorf("new runner configuration check failed: %w", redact(err.Error(), c.Token))
	}
	helperName := "updater"
	if runtime.GOOS == "windows" {
		helperName += ".exe"
	}
	update.helper = filepath.Join(dir, helperName)
	if err = copyFile(target, update.helper, 0700); err != nil {
		return nil, fmt.Errorf("stage upgrade helper: %w", err)
	}
	logPath := filepath.Join(dir, "upgrade.log")
	update.logFile, err = os.OpenFile(logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err != nil {
		return nil, err
	}
	return update, nil
}

func (c *Client) download(ctx context.Context, request Request, destination string) (err error) {
	base := *c.Endpoint
	switch base.Scheme {
	case "wss":
		base.Scheme = "https"
	case "ws":
		base.Scheme = "http"
	default:
		return errors.New("unsupported runner endpoint scheme")
	}
	base.Path = strings.TrimSuffix(base.Path, "/ws/agent") + "/api/agent-nodes/runner-package/download"
	base.RawPath, base.Fragment = "", ""
	query := url.Values{"type": {"GO"}, "os": {runtime.GOOS}, "arch": {runtime.GOARCH}, "token": {c.Token}}
	base.RawQuery = query.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base.String(), nil)
	if err != nil {
		return err
	}
	transport := &http.Transport{TLSClientConfig: c.TLSConfig, Proxy: http.ProxyFromEnvironment}
	client := &http.Client{Transport: transport}
	defer transport.CloseIdleConnections()
	response, err := client.Do(req)
	if err != nil {
		return fmt.Errorf("download upgrade: %w", redact(err.Error(), c.Token))
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		_, _ = io.Copy(io.Discard, io.LimitReader(response.Body, 4096))
		return fmt.Errorf("download upgrade returned HTTP %d", response.StatusCode)
	}
	if response.ContentLength >= 0 && response.ContentLength != request.SizeBytes {
		return errors.New("upgrade Content-Length does not match upgrade frame")
	}
	file, err := os.OpenFile(destination, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, file.Close()) }()
	hash := sha256.New()
	written, err := io.Copy(io.MultiWriter(file, hash), io.LimitReader(response.Body, request.SizeBytes+1))
	if err != nil {
		return fmt.Errorf("save upgrade: %w", err)
	}
	if written != request.SizeBytes {
		return fmt.Errorf("upgrade size mismatch: expected %d, got %d", request.SizeBytes, written)
	}
	expected, _ := hex.DecodeString(request.SHA256)
	if subtle.ConstantTimeCompare(hash.Sum(nil), expected) != 1 {
		return errors.New("upgrade SHA-256 mismatch")
	}
	return nil
}

func extractBinary(archivePath, destination string) (err error) {
	if runtime.GOOS == "windows" {
		err = extractZip(archivePath, destination)
	} else {
		err = extractTarGz(archivePath, destination)
	}
	if err != nil {
		return fmt.Errorf("extract upgrade: %w", err)
	}
	return nil
}

func extractZip(archivePath, destination string) error {
	reader, err := zip.OpenReader(archivePath)
	if err != nil {
		return err
	}
	defer reader.Close()
	name := "devmind-agent-runner-go.exe"
	var matches []*zip.File
	for _, entry := range reader.File {
		if err := safeArchivePath(entry.Name); err != nil {
			return err
		}
		if entry.Name == name {
			matches = append(matches, entry)
		}
	}
	if len(matches) != 1 || matches[0].FileInfo().IsDir() {
		return fmt.Errorf("archive must contain exactly one root %s", name)
	}
	source, err := matches[0].Open()
	if err != nil {
		return err
	}
	defer source.Close()
	return writeExecutable(destination, source)
}

func extractTarGz(archivePath, destination string) (err error) {
	file, err := os.Open(archivePath)
	if err != nil {
		return err
	}
	defer file.Close()
	compressed, err := gzip.NewReader(file)
	if err != nil {
		return err
	}
	defer compressed.Close()
	reader := tar.NewReader(compressed)
	name := "devmind-agent-runner-go"
	found := false
	for {
		header, nextErr := reader.Next()
		if errors.Is(nextErr, io.EOF) {
			break
		}
		if nextErr != nil {
			return nextErr
		}
		if err := safeArchivePath(header.Name); err != nil {
			return err
		}
		if header.Typeflag != tar.TypeReg && header.Typeflag != tar.TypeRegA && header.Typeflag != tar.TypeDir {
			return fmt.Errorf("archive contains link or special file %s", header.Name)
		}
		if header.Name == name {
			if found || header.Size <= 0 {
				return errors.New("archive contains an empty or duplicate runner binary")
			}
			found = true
			if err := writeExecutable(destination, reader); err != nil {
				return err
			}
		}
	}
	if !found {
		return fmt.Errorf("archive does not contain root %s", name)
	}
	return nil
}

func safeArchivePath(name string) error {
	if name == "" || strings.HasPrefix(name, "/") || strings.Contains(name, "\\") || strings.Contains(name, ":") {
		return fmt.Errorf("unsafe archive path %q", name)
	}
	for _, segment := range strings.Split(name, "/") {
		if segment == ".." {
			return fmt.Errorf("archive path traversal %q", name)
		}
	}
	return nil
}

func writeExecutable(destination string, source io.Reader) (err error) {
	file, err := os.OpenFile(destination, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0755)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, file.Close()) }()
	written, err := io.Copy(file, io.LimitReader(source, maxArchiveBytes+1))
	if err != nil {
		return err
	}
	if written == 0 || written > maxArchiveBytes {
		return errors.New("invalid runner binary size")
	}
	return file.Sync()
}

func checkConfiguration(ctx context.Context, binary string, args []string, token string) error {
	checkArgs := append([]string(nil), args...)
	checkArgs = append(checkArgs, "-check-config")
	command := exec.CommandContext(ctx, binary, checkArgs...)
	// Environment-only tokens must also work for the staged binary. Keep the
	// credential in the child environment rather than adding it to command args.
	command.Env = append(os.Environ(), "DEVMIND_RUNNER_TOKEN="+token)
	output, err := command.CombinedOutput()
	if err != nil {
		if len(output) > 4096 {
			output = output[:4096]
		}
		return fmt.Errorf("%w: %s", err, strings.TrimSpace(string(output)))
	}
	return nil
}

func copyFile(source, destination string, mode os.FileMode) (err error) {
	input, err := os.Open(source)
	if err != nil {
		return err
	}
	defer input.Close()
	output, err := os.OpenFile(destination, os.O_CREATE|os.O_EXCL|os.O_WRONLY, mode)
	if err != nil {
		return err
	}
	defer func() { err = errors.Join(err, output.Close()) }()
	_, err = io.Copy(output, input)
	return err
}

func redact(message, token string) error {
	if token != "" {
		message = strings.ReplaceAll(message, token, "[redacted]")
		if escaped := url.QueryEscape(token); escaped != token {
			message = strings.ReplaceAll(message, escaped, "[redacted]")
		}
	}
	return errors.New(message)
}
