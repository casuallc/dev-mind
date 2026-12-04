package sessionio

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"regexp"
	"strings"
)

var contextName = regexp.MustCompile(`^[a-zA-Z0-9._-]+$`)

type contextPackage struct {
	SchemaVersion               int
	ClaudeMd, SettingsLocalJSON string
	Skills                      []struct {
		Name  string
		Files map[string][]byte
	}
	Docs   []struct{ DocID, Title, ContentMd string }
	Inputs []struct {
		Path   string
		Base64 []byte
	}
}

func MaterializeContext(shared, code *os.Root, body []byte) error {
	var pkg contextPackage
	if err := json.Unmarshal(body, &pkg); err != nil {
		return errors.New("invalid context package")
	}
	if pkg.SchemaVersion < 1 || pkg.SchemaVersion > 2 {
		return fmt.Errorf("unsupported context package schema %d", pkg.SchemaVersion)
	}
	return pkg.materialize(shared, code)
}

func (p contextPackage) materialize(shared, code *os.Root) error {
	if injection := strings.TrimSpace(p.ClaudeMd); injection != "" {
		if err := writeContextFile(code, "CLAUDE.local.md", []byte(injection+"\n")); err != nil {
			return err
		}
	}
	if strings.TrimSpace(p.SettingsLocalJSON) != "" {
		if err := writeContextFile(shared, ".claude/settings.local.json", []byte(p.SettingsLocalJSON)); err != nil {
			return err
		}
	}
	for _, skill := range p.Skills {
		if !safeContextName(skill.Name) {
			return errors.New("invalid context skill name")
		}
		for name, data := range skill.Files {
			if !fs.ValidPath(name) || name == "." || strings.ContainsAny(name, `\:`) ||
				strings.Contains(name, "..") || !filepath.IsLocal(filepath.FromSlash(name)) {
				return errors.New("invalid context skill file path")
			}
			if err := writeContextFile(shared, ".claude/skills/"+skill.Name+"/"+name, data); err != nil {
				return err
			}
		}
	}
	for _, doc := range p.Docs {
		if !safeContextName(doc.DocID) {
			return errors.New("invalid context document identifier")
		}
		title := doc.Title
		if strings.TrimSpace(title) == "" {
			title = doc.DocID
		}
		body := "# " + title + "\n\n" + doc.ContentMd
		if err := writeContextFile(code, ".devmind/docs/"+doc.DocID+".md", []byte(body)); err != nil {
			return err
		}
	}
	for _, input := range p.Inputs {
		for _, segment := range strings.Split(input.Path, "/") {
			if !safeContextName(segment) {
				return errors.New("invalid context attachment path")
			}
		}
		if err := writeContextFile(code, ".devmind/input/"+input.Path, input.Base64); err != nil {
			return err
		}
	}
	return nil
}

func safeContextName(name string) bool {
	return name != "." && !strings.Contains(name, "..") &&
		contextName.MatchString(name) && filepath.IsLocal(name)
}

func writeContextFile(work *os.Root, name string, data []byte) error {
	target := filepath.FromSlash(name)
	if err := work.MkdirAll(filepath.Dir(target), 0700); err != nil {
		return errors.New("could not create context directory")
	}
	if err := work.WriteFile(target, data, 0600); err != nil {
		return errors.New("could not write context file")
	}
	return nil
}
