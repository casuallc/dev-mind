package sessionio

import (
	"crypto/rand"
	"encoding/base64"
	"errors"
	"os"
	"path"
	"path/filepath"
	"regexp"
	"strings"
	"unicode"
)

var attachmentID = regexp.MustCompile(`^[a-zA-Z0-9_-]{1,100}$`)

type InputFile struct{ ID, Name, Data string }

func WithInputFiles(work *os.Root, text string, files []InputFile) string {
	if len(files) == 0 {
		return text
	}
	var note strings.Builder
	if strings.TrimSpace(text) != "" {
		note.WriteString(text + "\n\n")
	}
	note.WriteString("用户附加文件已保存到工作区：\n")
	for _, file := range files {
		name := incomingName(file.Name)
		target, err := saveInputFile(work, file, name)
		if err != nil {
			note.WriteString("- " + name + "（未能送达：无法保存附件）\n")
			continue
		}
		note.WriteString("- " + target + "（可用 Read 查看）\n")
	}
	note.WriteString("请先用 Read 工具查看已送达的文件，再回应用户。")
	return note.String()
}

func incomingName(raw string) string {
	name := strings.TrimSpace(path.Base(strings.ReplaceAll(raw, `\`, "/")))
	name = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || strings.ContainsRune(`<>:"|?*`, r) {
			return '_'
		}
		return r
	}, name)
	name = strings.TrimRight(strings.ReplaceAll(name, "..", "_"), ". ")
	if name == "" || name == "/" {
		return "file"
	}
	return name
}

func saveInputFile(work *os.Root, file InputFile, name string) (string, error) {
	const dir = ".devmind/incoming"
	data, err := base64.StdEncoding.DecodeString(file.Data)
	if err != nil {
		return "", err
	}
	if err := work.MkdirAll(filepath.FromSlash(dir), 0700); err != nil {
		return "", err
	}
	id := file.ID
	if !attachmentID.MatchString(id) {
		id = rand.Text()
	}
	target := dir + "/" + id + "-" + name
	handle, err := work.OpenFile(filepath.FromSlash(target), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if errors.Is(err, os.ErrExist) {
		target = dir + "/" + rand.Text() + "-" + name
		handle, err = work.OpenFile(filepath.FromSlash(target), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	}
	if err != nil {
		return "", err
	}
	_, writeErr := handle.Write(data)
	if err := errors.Join(writeErr, handle.Close()); err != nil {
		_ = work.Remove(filepath.FromSlash(target))
		return "", err
	}
	return target, nil
}
