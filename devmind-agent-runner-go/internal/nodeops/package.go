package nodeops

import (
	"archive/zip"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/transfer"
)

const (
	packageDownloadLimit = 4 << 30
	packageExtractLimit  = 32 << 30
	packageEntryLimit    = 100_000
)

type Package struct {
	ID                   int64
	InstallDir, FileName string
	Manifest             transfer.Manifest
}

// InstallPackage stages a classification package beside its final directory.
// The caller serializes installs for a package ID.
func InstallPackage(ctx context.Context, workspaceRoot string, client *transfer.Client, pkg Package) (string, error) {
	id := strconv.FormatInt(pkg.ID, 10)
	name := "pkg-" + id
	if pkg.ID <= 0 || filepath.ToSlash(pkg.InstallDir) != "packages/"+name ||
		strings.ContainsAny(pkg.FileName, "\r\n\x00") {
		return "", errors.New("invalid classification package destination or filename")
	}
	abs, err := filepath.Abs(workspaceRoot)
	if err != nil {
		return "", errors.New("could not resolve node workspace root")
	}
	workspace, err := os.OpenRoot(abs)
	if err != nil {
		return "", errors.New("could not open node workspace root")
	}
	defer workspace.Close()
	classify, err := openDirectory(workspace, "classify")
	if err != nil {
		return "", err
	}
	defer classify.Close()
	packages, err := openDirectory(classify, "packages")
	if err != nil {
		return "", err
	}
	defer packages.Close()
	stage := name + ".tmp"
	if err := recoverPackage(packages, name, stage); err != nil {
		return "", err
	}

	if err := packages.Mkdir(stage, 0700); err != nil {
		return "", errors.New("could not create package staging directory")
	}
	defer func() {
		if !packageMarkerPending(packages, stage) {
			removeInstallFiles(packages, stage)
		}
	}()
	root, err := packages.OpenRoot(stage)
	if err != nil {
		return "", errors.New("could not open package staging directory")
	}
	defer root.Close()
	if err := stagePackage(ctx, root, client, pkg, id); err != nil {
		return "", err
	}
	if err := ctx.Err(); err != nil {
		return "", err
	}
	if err := publishPackage(packages, name, stage); err != nil {
		return "", err
	}
	return filepath.Join(packages.Name(), name), nil
}

func openDirectory(root *os.Root, name string) (*os.Root, error) {
	if err := root.Mkdir(name, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return nil, errors.New("could not create classification directory")
	}
	info, err := root.Lstat(name)
	if err != nil || !info.IsDir() {
		return nil, errors.New("classification path must be a directory")
	}
	dir, err := root.OpenRoot(name)
	if err != nil {
		return nil, errors.New("could not open classification directory")
	}
	opened, err := dir.Stat(".")
	if err != nil || !os.SameFile(info, opened) {
		dir.Close()
		return nil, errors.New("classification directory changed during lookup")
	}
	return dir, nil
}

func stagePackage(ctx context.Context, root *os.Root, client *transfer.Client, pkg Package, id string) error {
	archive, err := root.OpenFile("download.zip", os.O_CREATE|os.O_EXCL|os.O_RDWR, 0600)
	if err != nil {
		return errors.New("could not create package download file")
	}
	defer archive.Close()
	if err := client.DownloadVerifiedTo(ctx, "/api/agent/classify/packages/"+id,
		pkg.Manifest, packageDownloadLimit, 25*time.Minute, archive); err != nil {
		return err
	}
	reader, err := zip.NewReader(archive, pkg.Manifest.TotalBytes)
	if err != nil || len(reader.File) == 0 || len(reader.File) > packageEntryLimit {
		return errors.New("invalid classification ZIP archive")
	}
	content, err := openDirectory(root, "content")
	if err != nil {
		return err
	}
	defer content.Close()
	remaining := uint64(packageExtractLimit)
	for _, entry := range reader.File {
		if err := ctx.Err(); err != nil {
			return err
		}
		if entry.UncompressedSize64 > remaining {
			return errors.New("classification package exceeds extraction limit")
		}
		if err := extractPackageEntry(ctx, content, entry); err != nil {
			return err
		}
		remaining -= entry.UncompressedSize64
	}
	marker := fmt.Sprintf("%s  %s\n", strings.ToLower(pkg.Manifest.SHA256), pkg.FileName)
	if err := root.WriteFile("sha256", []byte(marker), 0600); err != nil {
		return errors.New("could not stage package checksum marker")
	}
	return nil
}

func extractPackageEntry(ctx context.Context, root *os.Root, entry *zip.File) error {
	name := strings.TrimSuffix(entry.Name, "/")
	if name == "." || name == "" || path.Clean(name) != name || strings.ContainsAny(name, "\\:\x00") {
		return errors.New("invalid classification ZIP path")
	}
	for _, part := range strings.Split(name, "/") {
		if strings.HasSuffix(part, " ") || strings.HasSuffix(part, ".") {
			return errors.New("invalid classification ZIP path")
		}
	}
	rel, err := filepath.Localize(name)
	if err != nil {
		return errors.New("invalid classification ZIP path")
	}
	if entry.Mode().IsDir() {
		if err := root.MkdirAll(rel, 0700); err != nil {
			return errors.New("could not create classification ZIP directory")
		}
		return nil
	}
	if !entry.Mode().IsRegular() {
		return errors.New("classification ZIP must contain only files and directories")
	}
	if err := root.MkdirAll(filepath.Dir(rel), 0700); err != nil {
		return errors.New("could not create classification ZIP directory")
	}
	src, err := entry.Open()
	if err != nil {
		return errors.New("could not open classification ZIP entry")
	}
	defer src.Close()
	file, err := root.OpenFile(rel, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600|entry.Mode().Perm()&0100)
	if err != nil {
		return errors.New("could not create classification ZIP file")
	}
	count, copyErr := io.Copy(file, io.LimitReader(packageReader{ctx, src}, int64(entry.UncompressedSize64)+1))
	if err := errors.Join(copyErr, file.Close()); err != nil || uint64(count) != entry.UncompressedSize64 {
		return errors.New("could not extract classification ZIP entry")
	}
	return nil
}

type packageReader struct {
	ctx context.Context
	src io.Reader
}

func (r packageReader) Read(p []byte) (int, error) {
	if err := r.ctx.Err(); err != nil {
		return 0, err
	}
	return r.src.Read(p)
}

// The stage retains its checksum until the directory has been published.
// A checksum still in the stage with no staged tree means a retry can finish publication.
func packageMarkerPending(root *os.Root, stage string) bool {
	if stageInfo, err := root.Lstat(stage); err != nil || !stageInfo.IsDir() {
		return false
	}
	_, contentErr := root.Lstat(filepath.Join(stage, "content"))
	marker, err := root.Lstat(filepath.Join(stage, "sha256"))
	return errors.Is(contentErr, os.ErrNotExist) && err == nil && marker.Mode().IsRegular()
}

func recoverPackage(root *os.Root, name, stage string) error {
	current, err := root.Lstat(name)
	if err == nil && !current.IsDir() || err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("invalid target package directory")
	}
	if err == nil && packageMarkerPending(root, stage) {
		if err := replacePackageMarker(root, name, stage); err != nil {
			return err
		}
	}
	if err := root.RemoveAll(stage); err != nil {
		return errors.New("could not clear interrupted package staging directory")
	}
	old, oldErr := root.Lstat(name + ".old")
	if errors.Is(oldErr, os.ErrNotExist) {
		return nil
	}
	if oldErr != nil || !old.IsDir() {
		return errors.New("invalid previous package directory")
	}
	if errors.Is(err, os.ErrNotExist) {
		if err := root.Rename(name+".old", name); err != nil {
			return errors.New("could not restore previous package directory")
		}
	}
	return nil
}

func publishPackage(root *os.Root, name, stage string) error {
	info, err := root.Lstat(name)
	previous := err == nil
	if previous && !info.IsDir() || err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("invalid target package directory")
	}
	backup := name + ".old"
	if previous {
		if err := root.RemoveAll(backup); err != nil {
			return errors.New("could not clear previous package backup")
		}
		if err := root.Rename(name, backup); err != nil {
			return errors.New("could not back up the installed package")
		}
	}
	content := filepath.Join(stage, "content")
	if err := root.Rename(content, name); err != nil {
		return errors.Join(errors.New("could not publish package directory"), restorePackage(root, backup, name, previous))
	}
	if err := replacePackageMarker(root, name, stage); err != nil {
		if rollbackErr := root.Rename(name, content); rollbackErr != nil {
			return errors.Join(err, errors.New("could not move staged package back"))
		}
		return errors.Join(err, restorePackage(root, backup, name, previous))
	}
	if previous {
		removeInstallFiles(root, backup)
	}
	return nil
}

func replacePackageMarker(root *os.Root, name, stage string) error {
	marker := name + ".sha256"
	if info, err := root.Lstat(marker); err == nil && !info.Mode().IsRegular() ||
		err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("invalid target package checksum marker")
	}
	if err := root.Rename(filepath.Join(stage, "sha256"), marker); err != nil {
		return errors.New("could not publish package checksum")
	}
	return nil
}

func restorePackage(root *os.Root, backup, name string, previous bool) error {
	if previous {
		if err := root.Rename(backup, name); err != nil {
			return errors.New("could not restore package from backup")
		}
	}
	return nil
}

func removeInstallFiles(root *os.Root, name string) {
	if err := root.RemoveAll(name); err != nil {
		log.Print("could not remove temporary classification package files")
	}
}
