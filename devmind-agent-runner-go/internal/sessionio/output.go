package sessionio

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"mime"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"time"
	"unicode/utf8"

	"devmind-agent-runner-go/internal/transfer"
	"devmind-agent-runner-go/internal/workspace"
)

const (
	maxTextOutput      = 1 << 20
	maxTextOutputTotal = 4 << 20
	maxBinaryOutput    = 20 << 20
	maxOutputsPerType  = 16
)

var outputName = regexp.MustCompile(`^[\p{L}\p{N}._-]{1,64}$`)

// UploadOutputs captures the top-level output files in the session code
// directory. A cutoff excludes old artifacts in a shared worklog workspace.
func UploadOutputs(ctx context.Context, client *transfer.Client, root *os.Root, id string, cutoff time.Time) error {
	dir, err := workspace.OpenChildDirectory(root, ".devmind/output")
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return errors.New("could not open the session output directory")
	}
	defer dir.Close()
	list, err := dir.Open(".")
	if err != nil {
		return errors.New("could not list the session output directory")
	}
	entries, err := list.ReadDir(-1)
	list.Close()
	if err != nil {
		return errors.New("could not list the session output directory")
	}
	sort.Slice(entries, func(i, j int) bool { return entries[i].Name() < entries[j].Name() })
	var texts []transfer.TextOutput
	var binaries []string
	var failures []error
	textTotal := 0
	for _, entry := range entries {
		if err := ctx.Err(); err != nil {
			return errors.Join(append(failures, err)...)
		}
		name := entry.Name()
		if !entry.Type().IsRegular() || name == "." || name == ".." || !outputName.MatchString(name) {
			continue
		}
		data, err := readOutput(dir, name, cutoff)
		if err != nil {
			log.Printf("skipped a session output file: %v", err)
		}
		if data == nil {
			continue
		}
		if !utf8.Valid(data) {
			if len(binaries) < maxOutputsPerType {
				binaries = append(binaries, name)
			}
			continue
		}
		if len(data) <= maxTextOutput && len(texts) < maxOutputsPerType {
			textTotal += len(data)
			if textTotal <= maxTextOutputTotal {
				texts = append(texts, transfer.TextOutput{Name: name, Content: string(data)})
			}
		}
	}
	if len(texts) > 0 {
		failures = append(failures, client.UploadTextOutputs(ctx, id, texts))
	}
	for _, name := range binaries {
		if err := ctx.Err(); err != nil {
			return errors.Join(append(failures, err)...)
		}
		// Read each attachment again so text reaches the server first and
		// only one large attachment needs to reside in memory at a time.
		data, err := readOutput(dir, name, cutoff)
		if err != nil {
			failures = append(failures, fmt.Errorf("%s: %w", name, err))
			continue
		}
		if data == nil || utf8.Valid(data) {
			failures = append(failures, fmt.Errorf("%s changed during output collection", name))
			continue
		}
		mimeType := mime.TypeByExtension(filepath.Ext(name))
		if err := client.UploadOutputAttachment(ctx, id, name, mimeType, data); err != nil {
			failures = append(failures, fmt.Errorf("%s: %w", name, err))
		}
	}
	return errors.Join(failures...)
}

func readOutput(dir *os.Root, name string, cutoff time.Time) ([]byte, error) {
	file, err := workspace.OpenRegularFile(dir, name)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return nil, errors.New("could not inspect the output file")
	}
	if info.ModTime().Before(cutoff) {
		return nil, nil
	}
	if info.Size() > maxBinaryOutput {
		return nil, errors.New("file exceeds the output size limit")
	}
	data, err := io.ReadAll(io.LimitReader(file, maxBinaryOutput+1))
	if err != nil {
		return nil, errors.New("could not read the output file")
	}
	if len(data) > maxBinaryOutput {
		return nil, errors.New("file exceeds the output size limit")
	}
	return data, nil
}
