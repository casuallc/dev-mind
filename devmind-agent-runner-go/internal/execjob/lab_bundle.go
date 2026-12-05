package execjob

import (
	"archive/zip"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"

	"devmind-agent-runner-go/internal/transfer"
)

const (
	labDownloadLimit = 64 << 20
	labExtractLimit  = 128 << 20
	labEntryLimit    = 256
	labManifestLimit = 64 << 10
)

func LabBundlePath(kind, id string) (string, error) {
	if kind != "evaluation" && kind != "finetune" {
		return "", errors.New("unsupported execution bundle kind")
	}
	number, err := strconv.ParseInt(id, 10, 64)
	if err != nil || number <= 0 || strconv.FormatInt(number, 10) != id {
		return "", errors.New("invalid decision lab bundle identifier")
	}
	return "/api/agent/decision-lab/bundles/" + kind + "/" + id, nil
}

// MaterializeLabBundle downloads the archive and returns the paths bound to
// the server command and its child environment.
func MaterializeLabBundle(ctx context.Context, client *transfer.Client, root *os.Root, path string) (map[string]string, error) {
	data, err := client.DownloadBounded(ctx, path, labDownloadLimit, 120*time.Second)
	if err != nil {
		return nil, err
	}
	return extractLabBundle(ctx, root, data)
}

func extractLabBundle(ctx context.Context, root *os.Root, data []byte) (map[string]string, error) {
	reader, err := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	if err != nil || len(reader.File) == 0 || len(reader.File) > labEntryLimit {
		return nil, errors.New("invalid decision lab ZIP archive")
	}
	files := make(map[string]*zip.File, len(reader.File))
	var total uint64
	for _, file := range reader.File {
		if !file.Mode().IsRegular() || !labFileName(file.Name) {
			return nil, errors.New("invalid decision lab ZIP entry")
		}
		key := strings.ToLower(file.Name)
		if files[key] != nil {
			return nil, errors.New("duplicate decision lab ZIP entry")
		}
		files[key] = file
		if file.UncompressedSize64 > labExtractLimit-total {
			return nil, errors.New("decision lab archive exceeds extraction limit")
		}
		total += file.UncompressedSize64
	}
	meta := files["bundle.json"]
	if meta == nil || meta.Name != "bundle.json" || meta.UncompressedSize64 > labManifestLimit {
		return nil, errors.New("missing or oversized decision lab manifest")
	}
	var manifest struct {
		Entry       string `json:"entry"`
		PayloadName string `json:"payloadName"`
	}
	var body bytes.Buffer
	if _, err := copyLabEntry(meta, &body, labManifestLimit); err != nil || json.Unmarshal(body.Bytes(), &manifest) != nil {
		return nil, errors.New("invalid decision lab manifest")
	}
	if strings.TrimSpace(manifest.PayloadName) == "" {
		manifest.PayloadName = "payload.json"
	}
	for _, name := range []string{manifest.Entry, manifest.PayloadName} {
		file := files[strings.ToLower(name)]
		if file == nil || file.Name != name || file == meta {
			return nil, errors.New("decision lab manifest points to a missing file")
		}
	}
	remaining := int64(labExtractLimit)
	for _, file := range reader.File {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		out, err := root.OpenFile(file.Name, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
		if err != nil {
			return nil, errors.New("could not create decision lab bundle file")
		}
		n, err := copyLabEntry(file, out, remaining)
		if errors.Join(err, out.Close()) != nil {
			return nil, errors.New("could not extract decision lab bundle file")
		}
		remaining -= n
	}
	return map[string]string{
		"DEVMIND_LAB_SCRIPT":  filepath.Join(root.Name(), manifest.Entry),
		"DEVMIND_LAB_PAYLOAD": filepath.Join(root.Name(), manifest.PayloadName),
	}, nil
}

func copyLabEntry(file *zip.File, target io.Writer, limit int64) (int64, error) {
	entry, err := file.Open()
	if err != nil {
		return 0, err
	}
	defer entry.Close()
	n, err := io.Copy(target, io.LimitReader(entry, limit+1))
	if err == nil && (n > limit || uint64(n) != file.UncompressedSize64) {
		return n, errors.New("invalid decision lab ZIP entry length")
	}
	return n, err
}

func labFileName(name string) bool {
	return name != "" && utf8.ValidString(name) && !strings.ContainsAny(name, `/\:*?"<>|`) &&
		strings.IndexFunc(name, unicode.IsControl) == -1 &&
		!strings.HasSuffix(name, " ") && !strings.HasSuffix(name, ".") && filepath.IsLocal(name)
}
