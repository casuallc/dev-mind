package execjob

import (
	"context"
	"crypto/sha256"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
)

const (
	programChunkBytes  = 128 << 10
	artifactFileLimit  = 2 << 20
	artifactTotalLimit = 20 << 20
	artifactCountLimit = 100
)

var (
	errProgramOutputOversized = errors.New("test program output exceeds size limit")
	errProgramOutputBudget    = errors.New("test program output exceeds collection limits")
)

// CollectProgram emits the v1 evidence protocol on exec_log before exec_exit.
func CollectProgram(ctx context.Context, root *os.Root, emit func(string, string)) error {
	if err := ctx.Err(); err != nil {
		return err
	}
	data, err := readProgramResult(root)
	switch {
	case err == nil:
		sendProgramFile("DEVMIND_PROGRAM_RESULT", "", data, emit)
	case errors.Is(err, errProgramOutputOversized):
		emit("stderr", "[runner] result.json exceeds the program result limit")
	case !errors.Is(err, fs.ErrNotExist):
		return err
	}
	dir, err := root.Lstat(programFiles)
	if errors.Is(err, fs.ErrNotExist) || err == nil && !dir.IsDir() {
		return nil
	}
	if err != nil {
		return err
	}
	count, total := 0, 0
	err = fs.WalkDir(root.FS(), programFiles, func(name string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if !entry.Type().IsRegular() {
			return nil
		}
		if count == artifactCountLimit {
			return errProgramOutputBudget
		}
		data, err := readProgramOutput(root, name, artifactFileLimit)
		if errors.Is(err, errProgramOutputOversized) {
			emit("stderr", "[runner] skipped oversized test program artifact")
			return nil
		}
		if err != nil {
			return err
		}
		if total+len(data) > artifactTotalLimit {
			return errProgramOutputBudget
		}
		relative := name[len(programFiles)+1:]
		prefix := base64.StdEncoding.EncodeToString([]byte(relative)) + " "
		sendProgramFile("DEVMIND_PROGRAM_ARTIFACT", prefix, data, emit)
		count++
		total += len(data)
		return nil
	})
	if errors.Is(err, errProgramOutputBudget) {
		emit("stderr", "[runner] remaining test program artifacts exceeded the collection limits")
		return nil
	}
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	return err
}

func readProgramResult(root *os.Root) ([]byte, error) {
	dir, err := root.Lstat(".devmind")
	if err != nil {
		return nil, err
	}
	if !dir.IsDir() {
		return nil, fs.ErrNotExist
	}
	return readProgramOutput(root, programResult, programJSONLimit)
}

func readProgramOutput(root *os.Root, name string, limit int64) ([]byte, error) {
	name = filepath.FromSlash(name)
	info, err := root.Lstat(name)
	if err != nil {
		return nil, err
	}
	if !info.Mode().IsRegular() {
		return nil, fs.ErrNotExist
	}
	if info.Size() > limit {
		return nil, errProgramOutputOversized
	}
	file, err := root.Open(name)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	opened, err := file.Stat()
	if err != nil || !os.SameFile(info, opened) {
		return nil, errors.New("test program output changed during collection")
	}
	data, err := io.ReadAll(io.LimitReader(file, limit+1))
	if int64(len(data)) > limit {
		return nil, errProgramOutputOversized
	}
	return data, err
}

func sendProgramFile(marker, prefix string, data []byte, emit func(string, string)) {
	emit("stdout", fmt.Sprintf("%s %s%d %x", marker, prefix, len(data), sha256.Sum256(data)))
	seq := 0
	for start := 0; start < len(data); start += programChunkBytes {
		end := min(start+programChunkBytes, len(data))
		emit("stdout", fmt.Sprintf("%s_CHUNK %s%d %s", marker, prefix, seq, base64.StdEncoding.EncodeToString(data[start:end])))
		seq++
	}
}
