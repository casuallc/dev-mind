// Package verify implements the CAP-73 artifact manifest, ZIP and incremental
// patch algorithms. It deliberately knows nothing about WebSocket or Git.
package verify

import (
	"archive/zip"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"unicode/utf8"
)

const (
	ManifestName = ".devmind-verify-manifest.json"
	StagingName  = ".devmind-verify-staging"

	DefaultMaxBytes  = int64(512 << 20)
	maxManifestBytes = int64(8 << 20)
	maxEntries       = 100000
)

var ErrBundleTooLarge = errors.New("VERIFY_BUNDLE_TOO_LARGE")

type Entry struct {
	Path   string `json:"path"`
	SHA256 string `json:"sha256"`
	Size   int64  `json:"size"`
}

type Manifest struct {
	Files []Entry `json:"files"`
}

func (m Manifest) byPath() (map[string]Entry, error) {
	if len(m.Files) > maxEntries {
		return nil, errors.New("verify manifest has too many files")
	}
	result := make(map[string]Entry, len(m.Files))
	for _, entry := range m.Files {
		if err := validPath(entry.Path); err != nil {
			return nil, err
		}
		if entry.Size < 0 || len(entry.SHA256) != sha256.Size*2 {
			return nil, errors.New("invalid verify manifest size or SHA-256")
		}
		if _, err := hex.DecodeString(entry.SHA256); err != nil {
			return nil, errors.New("invalid verify manifest SHA-256")
		}
		if _, exists := result[entry.Path]; exists {
			return nil, errors.New("duplicate verify manifest path")
		}
		result[entry.Path] = entry
	}
	return result, nil
}

func validPath(name string) error {
	if name == "" || len(name) > 4096 || !utf8.ValidString(name) ||
		strings.ContainsRune(name, 0) || strings.ContainsAny(name, "\\:") ||
		strings.HasPrefix(name, "/") || !fs.ValidPath(name) {
		return errors.New("unsafe verify artifact path")
	}
	for _, part := range strings.Split(name, "/") {
		if part == "" || part == "." || part == ".." || part == ManifestName ||
			part == StagingName || strings.EqualFold(part, ".git") {
			return errors.New("unsafe verify artifact path")
		}
	}
	return nil
}

func normalizedLimit(limit int64) int64 {
	if limit <= 0 || limit > DefaultMaxBytes {
		return DefaultMaxBytes
	}
	return limit
}

// Pack writes a deterministic-path ZIP with the manifest as its first entry.
// File order, path separators and hashes are stable; ZIP timestamps are not
// used for synchronization decisions.
func Pack(output *os.Root, destination io.Writer, maxBytes int64) (Manifest, error) {
	manifest := Manifest{}
	limit := normalizedLimit(maxBytes)
	var total int64
	err := fs.WalkDir(output.FS(), ".", func(name string, item fs.DirEntry, walkErr error) error {
		if walkErr != nil {
			return walkErr
		}
		if name == "." {
			return nil
		}
		if item.IsDir() {
			if item.Name() == StagingName || strings.EqualFold(item.Name(), ".git") {
				return fs.SkipDir
			}
			return nil
		}
		if item.Name() == ManifestName || item.Type()&os.ModeSymlink != 0 || !item.Type().IsRegular() {
			return errors.New("verify output contains a symbolic link or non-regular file")
		}
		if err := validPath(name); err != nil {
			return err
		}
		info, err := item.Info()
		if err != nil {
			return err
		}
		if info.Size() > limit-total {
			return ErrBundleTooLarge
		}
		total += info.Size()
		file, err := output.Open(name)
		if err != nil {
			return err
		}
		defer file.Close()
		hash := sha256.New()
		size, err := io.Copy(hash, file)
		if err != nil {
			return err
		}
		if size != info.Size() {
			return errors.New("verify output changed while hashing")
		}
		manifest.Files = append(manifest.Files, Entry{Path: name, SHA256: hex.EncodeToString(hash.Sum(nil)), Size: size})
		if len(manifest.Files) > maxEntries {
			return errors.New("verify output has too many files")
		}
		return nil
	})
	if err != nil {
		return Manifest{}, classifySizeError(err)
	}
	sort.Slice(manifest.Files, func(i, j int) bool { return manifest.Files[i].Path < manifest.Files[j].Path })
	if _, err := manifest.byPath(); err != nil {
		return Manifest{}, err
	}

	counter := &limitedWriter{writer: destination, remaining: limit}
	archive := zip.NewWriter(counter)
	manifestBytes, err := json.Marshal(manifest)
	if err != nil {
		return Manifest{}, err
	}
	if err := writeZIPFile(archive, ManifestName, manifestBytes); err != nil {
		archive.Close()
		return Manifest{}, classifySizeError(err)
	}
	for _, entry := range manifest.Files {
		file, err := output.Open(entry.Path)
		if err != nil {
			archive.Close()
			return Manifest{}, err
		}
		header := &zip.FileHeader{Name: entry.Path, Method: zip.Deflate}
		header.SetMode(0o644)
		writer, err := archive.CreateHeader(header)
		var size int64
		hash := sha256.New()
		if err == nil {
			size, err = io.Copy(io.MultiWriter(writer, hash), file)
		}
		closeErr := file.Close()
		if err == nil {
			err = closeErr
		}
		if err == nil && (size != entry.Size || hex.EncodeToString(hash.Sum(nil)) != entry.SHA256) {
			err = errors.New("verify output changed while packing")
		}
		if err != nil {
			archive.Close()
			return Manifest{}, classifySizeError(err)
		}
	}
	if err := archive.Close(); err != nil {
		return Manifest{}, classifySizeError(err)
	}
	return manifest, nil
}

func writeZIPFile(archive *zip.Writer, name string, content []byte) error {
	header := &zip.FileHeader{Name: name, Method: zip.Deflate}
	header.SetMode(0o644)
	writer, err := archive.CreateHeader(header)
	if err != nil {
		return err
	}
	_, err = writer.Write(content)
	return err
}

type limitedWriter struct {
	writer    io.Writer
	remaining int64
}

func (w *limitedWriter) Write(content []byte) (int, error) {
	if int64(len(content)) > w.remaining {
		return 0, ErrBundleTooLarge
	}
	n, err := w.writer.Write(content)
	w.remaining -= int64(n)
	return n, err
}

func classifySizeError(err error) error {
	if errors.Is(err, ErrBundleTooLarge) {
		return fmt.Errorf("%w: bundle exceeds the configured limit", ErrBundleTooLarge)
	}
	return err
}

// Unpack validates and extracts a downloaded bundle into an empty staging
// directory. The target patch directory is never touched by this function.
func Unpack(bundle *os.File, staging *os.Root, maxBytes int64) (Manifest, error) {
	info, err := bundle.Stat()
	if err != nil {
		return Manifest{}, errors.New("could not inspect the verify bundle")
	}
	if _, err := bundle.Seek(0, io.SeekStart); err != nil {
		return Manifest{}, err
	}
	archive, err := zip.NewReader(bundle, info.Size())
	if err != nil || len(archive.File) == 0 || archive.File[0].Name != ManifestName {
		return Manifest{}, errors.New("verify bundle has no leading manifest")
	}
	if len(archive.File) > maxEntries+1 {
		return Manifest{}, errors.New("verify bundle has too many entries")
	}
	manifestEntry := archive.File[0]
	if manifestEntry.UncompressedSize64 > uint64(maxManifestBytes) {
		return Manifest{}, errors.New("verify manifest is too large")
	}
	raw, err := readZIPEntry(manifestEntry, maxManifestBytes)
	if err != nil || int64(len(raw)) > maxManifestBytes {
		return Manifest{}, errors.New("could not read the verify manifest")
	}
	var manifest Manifest
	if err := json.Unmarshal(raw, &manifest); err != nil {
		return Manifest{}, errors.New("invalid verify manifest JSON")
	}
	expected, err := manifest.byPath()
	if err != nil {
		return Manifest{}, err
	}
	limit := normalizedLimit(maxBytes)
	var total int64
	seen := make(map[string]bool, len(expected))
	for _, item := range archive.File[1:] {
		if err := validPath(item.Name); err != nil {
			return Manifest{}, err
		}
		entry, ok := expected[item.Name]
		if !ok || seen[item.Name] {
			return Manifest{}, errors.New("verify bundle contains an unlisted or duplicate file")
		}
		seen[item.Name] = true
		if item.Mode()&os.ModeSymlink != 0 || !item.Mode().IsRegular() {
			return Manifest{}, errors.New("verify bundle contains a symbolic link or non-regular file")
		}
		if item.UncompressedSize64 > uint64(limit) {
			return Manifest{}, ErrBundleTooLarge
		}
		if int64(item.UncompressedSize64) != entry.Size || int64(item.UncompressedSize64) > limit-total {
			if int64(item.UncompressedSize64) > limit-total {
				return Manifest{}, ErrBundleTooLarge
			}
			return Manifest{}, errors.New("verify bundle file size does not match its manifest")
		}
		total += entry.Size
		if err := makeParents(staging, item.Name); err != nil {
			return Manifest{}, err
		}
		output, err := staging.OpenFile(item.Name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
		if err != nil {
			return Manifest{}, errors.New("could not create a staged verify file")
		}
		input, err := item.Open()
		if err != nil {
			output.Close()
			return Manifest{}, err
		}
		hash := sha256.New()
		written, copyErr := io.Copy(io.MultiWriter(output, hash), io.LimitReader(input, entry.Size+1))
		inputErr := input.Close()
		closeErr := output.Close()
		if copyErr != nil || inputErr != nil || closeErr != nil || written != entry.Size ||
			hex.EncodeToString(hash.Sum(nil)) != strings.ToLower(entry.SHA256) {
			return Manifest{}, errors.New("verify bundle checksum mismatch: " + item.Name)
		}
	}
	if len(seen) != len(expected) {
		return Manifest{}, errors.New("verify bundle is missing a manifest file")
	}
	return manifest, nil
}

func readZIPEntry(entry *zip.File, limit int64) ([]byte, error) {
	input, err := entry.Open()
	if err != nil {
		return nil, err
	}
	defer input.Close()
	return io.ReadAll(io.LimitReader(input, limit+1))
}

// ReadLocalManifest treats absent, oversized or corrupt local state as an
// empty manifest, as required for recovering an environment node.
func ReadLocalManifest(state *os.Root, key string) Manifest {
	file, err := state.Open(key + ".json")
	if err != nil {
		return Manifest{}
	}
	defer file.Close()
	raw, err := io.ReadAll(io.LimitReader(file, maxManifestBytes+1))
	if err != nil || int64(len(raw)) > maxManifestBytes {
		return Manifest{}
	}
	var manifest Manifest
	if json.Unmarshal(raw, &manifest) != nil {
		return Manifest{}
	}
	if _, err := manifest.byPath(); err != nil {
		return Manifest{}
	}
	return manifest
}

// WriteManifest atomically publishes state only after a successful patch.
func WriteManifest(state *os.Root, key string, manifest Manifest) error {
	if _, err := manifest.byPath(); err != nil {
		return err
	}
	sort.Slice(manifest.Files, func(i, j int) bool { return manifest.Files[i].Path < manifest.Files[j].Path })
	raw, err := json.Marshal(manifest)
	if err != nil {
		return err
	}
	temporary := key + ".json.tmp"
	file, err := state.OpenFile(temporary, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return errors.New("could not create the verify manifest state")
	}
	_, writeErr := file.Write(raw)
	closeErr := file.Close()
	if writeErr != nil || closeErr != nil {
		state.Remove(temporary)
		return errors.New("could not write the verify manifest state")
	}
	if err := state.Rename(temporary, key+".json"); err != nil {
		state.Remove(temporary)
		return errors.New("could not publish the verify manifest state")
	}
	return nil
}

// Apply synchronizes only paths listed by this requirement's old and new
// manifests. Unrelated environment configuration, logs and data are preserved.
func Apply(target, staging *os.Root, oldManifest, newManifest Manifest) (int, error) {
	if _, err := oldManifest.byPath(); err != nil {
		return 0, err
	}
	newFiles, err := newManifest.byPath()
	if err != nil {
		return 0, err
	}
	changed := 0
	for _, entry := range newManifest.Files {
		same, err := sameFile(target, entry)
		if err != nil {
			return changed, err
		}
		if same {
			continue
		}
		if err := makeParents(target, entry.Path); err != nil {
			return changed, err
		}
		if info, err := target.Lstat(entry.Path); err == nil {
			if info.IsDir() {
				return changed, errors.New("verify patch target is a directory: " + entry.Path)
			}
			if err := target.Remove(entry.Path); err != nil {
				return changed, errors.New("could not replace verify patch target: " + entry.Path)
			}
		} else if !errors.Is(err, os.ErrNotExist) {
			return changed, err
		}
		if err := copyFile(staging, target, entry.Path); err != nil {
			return changed, err
		}
		changed++
	}
	for _, entry := range oldManifest.Files {
		if _, retained := newFiles[entry.Path]; retained {
			continue
		}
		info, err := target.Lstat(entry.Path)
		if errors.Is(err, os.ErrNotExist) {
			continue
		}
		if err != nil {
			return changed, err
		}
		if info.IsDir() {
			return changed, errors.New("verify patch deletion target is a directory: " + entry.Path)
		}
		if err := target.Remove(entry.Path); err != nil {
			return changed, errors.New("could not delete stale verify file: " + entry.Path)
		}
		changed++
	}
	return changed, nil
}

func sameFile(root *os.Root, entry Entry) (bool, error) {
	info, err := root.Lstat(entry.Path)
	if errors.Is(err, os.ErrNotExist) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	if info.Mode()&os.ModeSymlink != 0 {
		return false, nil
	}
	if !info.Mode().IsRegular() {
		if info.IsDir() {
			return false, errors.New("verify patch target is a directory: " + entry.Path)
		}
		return false, nil
	}
	if info.Size() != entry.Size {
		return false, nil
	}
	file, err := root.Open(entry.Path)
	if err != nil {
		return false, err
	}
	defer file.Close()
	hash := sha256.New()
	if _, err := io.Copy(hash, file); err != nil {
		return false, err
	}
	return hex.EncodeToString(hash.Sum(nil)) == strings.ToLower(entry.SHA256), nil
}

func copyFile(source, target *os.Root, name string) error {
	input, err := source.Open(name)
	if err != nil {
		return errors.New("could not read a staged verify file")
	}
	defer input.Close()
	temporary := name + ".devmind-verify-tmp"
	if info, err := target.Lstat(temporary); err == nil {
		if info.IsDir() {
			return errors.New("unsafe temporary verify patch path")
		}
		if err := target.Remove(temporary); err != nil {
			return errors.New("could not clear a stale temporary verify patch file")
		}
	}
	output, err := target.OpenFile(temporary, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return errors.New("could not create a temporary verify patch file")
	}
	_, copyErr := io.Copy(output, input)
	closeErr := output.Close()
	if copyErr != nil || closeErr != nil {
		target.Remove(temporary)
		return errors.New("could not write verify patch file: " + name)
	}
	if err := target.Rename(temporary, name); err != nil {
		target.Remove(temporary)
		return errors.New("could not publish verify patch file: " + name)
	}
	return nil
}

func makeParents(root *os.Root, name string) error {
	parts := strings.Split(filepath.ToSlash(filepath.Dir(name)), "/")
	path := ""
	for _, part := range parts {
		if part == "" || part == "." {
			continue
		}
		if path == "" {
			path = part
		} else {
			path += "/" + part
		}
		info, err := root.Lstat(path)
		if errors.Is(err, os.ErrNotExist) {
			if err := root.Mkdir(path, 0o755); err != nil && !errors.Is(err, os.ErrExist) {
				return errors.New("could not create verify patch parent directory")
			}
			continue
		}
		if err != nil {
			return err
		}
		if !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
			return errors.New("unsafe verify patch parent directory")
		}
	}
	return nil
}
