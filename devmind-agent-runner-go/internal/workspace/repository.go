package workspace

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/process"
)

var workspaceID = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,150}$`)

type Repository struct {
	RemoteURL, BaseBranch, Branch, Token string
}

type Managed struct {
	Directory
	Code     *os.Root
	CodePath string
}

func (m *Managed) HasLocalChanges(ctx context.Context) (bool, error) {
	output, err := git(ctx, m.Code.Name(), "status", "--porcelain", "--untracked-files=normal")
	return output != "", err
}

func (m *Managed) Close() error {
	return errors.Join(m.Code.Close(), m.Directory.Close())
}

func (m *Manager) OpenRepository(ctx context.Context, project, owner, key string, repo Repository) (*Managed, error) {
	if !validComponent(project) || !validComponent(owner) || (key != "" && !validComponent(key)) {
		return nil, errors.New("invalid project, workspace owner or workspace key")
	}
	if err := repo.validate(); err != nil {
		return nil, err
	}
	relative := filepath.Join(project, owner)
	if err := m.makeDirectories(relative); err != nil {
		return nil, errors.New("could not create the project workspace")
	}
	shared, err := m.root.OpenRoot(relative)
	if err != nil {
		return nil, errors.New("could not open the project workspace")
	}
	codePath := "work"
	if key != "" {
		codePath = filepath.Join("worktrees", key)
	}
	leaseKey := pathKey(filepath.Join(shared.Name(), codePath))
	if !m.acquire(leaseKey) {
		shared.Close()
		return nil, errors.New("worktree already has an active session")
	}
	dir := Directory{Root: shared, cleanup: func() error {
		m.active.Delete(leaseKey)
		return nil
	}}
	code, err := m.prepareRepository(ctx, shared, codePath, repo)
	if err != nil {
		dir.Close()
		return nil, err
	}
	return &Managed{Directory: dir, Code: code, CodePath: filepath.ToSlash(codePath)}, nil
}

func (m *Manager) prepareRepository(ctx context.Context, shared *os.Root, codePath string, repo Repository) (*os.Root, error) {
	cache := filepath.Join(shared.Name(), "main")
	value, _ := m.caches.LoadOrStore(pathKey(cache), make(chan struct{}, 1))
	lock := value.(chan struct{})
	select {
	case lock <- struct{}{}:
		defer func() { <-lock }()
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	if err := repo.ensureCache(ctx, shared, cache); err != nil {
		return nil, err
	}
	if strings.ContainsRune(codePath, filepath.Separator) {
		if err := makeDirectory(shared, "worktrees"); err != nil {
			return nil, errors.New("could not create the worktrees directory")
		}
	}
	if err := repo.ensureWorktree(ctx, shared, cache, codePath); err != nil {
		return nil, err
	}
	code, err := shared.OpenRoot(codePath)
	if err != nil {
		return nil, errors.New("could not open the code worktree")
	}
	tracked, err := git(ctx, code.Name(), "ls-files", "--", "CLAUDE.local.md", ".devmind/docs", ".devmind/input", ".devmind/incoming")
	if err != nil || tracked != "" {
		code.Close()
		return nil, errors.New("could not reserve platform context paths in the worktree")
	}
	if err := writeRoutingFile(shared); err != nil {
		code.Close()
		return nil, err
	}
	return code, nil
}

func (r Repository) validate() error {
	if r.RemoteURL == "" || strings.HasPrefix(r.RemoteURL, "-") || strings.ContainsAny(r.RemoteURL, "\r\n\x00") ||
		r.Branch == "" || strings.ContainsAny(r.Branch, "\r\n\x00") {
		return errors.New("invalid Git repository or branch")
	}
	if filepath.IsAbs(r.RemoteURL) {
		if r.Token == "" {
			return nil
		}
		return errors.New("Git token requires an HTTPS remote")
	}
	u, err := url.Parse(r.RemoteURL)
	if err != nil || u.Hostname() == "" || u.RawQuery != "" || u.Fragment != "" ||
		(u.Scheme != "https" && u.Scheme != "http" && u.Scheme != "ssh") ||
		(u.User != nil && (u.Scheme != "ssh" || u.User.String() != u.User.Username())) {
		return errors.New("use an absolute local path or an HTTP(S)/SSH Git URL without embedded credentials")
	}
	if r.Token != "" && u.Scheme != "https" {
		return errors.New("Git token requires an HTTPS remote")
	}
	return nil
}

func (r Repository) ensureCache(ctx context.Context, shared *os.Root, cache string) error {
	if info, err := shared.Lstat("main"); errors.Is(err, os.ErrNotExist) {
		temp, err := os.MkdirTemp(shared.Name(), ".clone-")
		if err != nil {
			return errors.New("could not create temporary clone directory")
		}
		defer os.RemoveAll(temp)
		if _, err := r.networkGit(ctx, 30*time.Minute, shared.Name(), "clone", "--no-local", "--", r.RemoteURL, temp); err != nil {
			return err
		}
		if err := shared.Rename(filepath.Base(temp), "main"); err != nil {
			return errors.New("could not publish the Git clone cache")
		}
	} else if err != nil || !info.IsDir() {
		return errors.New("invalid Git clone cache directory")
	}
	if info, err := shared.Lstat("main/.git"); err != nil || !info.IsDir() {
		return errors.New("clone cache has no local Git metadata directory")
	}
	check, err := git(ctx, cache, "rev-parse", "--show-toplevel")
	if err != nil || pathKey(check) != pathKey(cache) {
		return errors.New("clone cache is not a Git repository")
	}
	if origin, err := git(ctx, cache, "config", "--local", "--get", "remote.origin.url"); err != nil || origin != r.RemoteURL {
		return errors.New("clone cache origin differs from the requested repository")
	}
	if _, err := r.networkGit(ctx, 5*time.Minute, cache, "fetch", "--prune", "origin"); err != nil {
		return err
	}
	return excludePlatformFiles(shared)
}

func (r Repository) ensureWorktree(ctx context.Context, shared *os.Root, cache, codePath string) error {
	if _, err := git(ctx, cache, "check-ref-format", "refs/heads/"+r.Branch); err != nil || strings.HasPrefix(r.Branch, "-") {
		return errors.New("invalid session Git branch")
	}
	code := filepath.Join(shared.Name(), codePath)
	if info, err := shared.Lstat(codePath); err == nil {
		if !info.IsDir() || !isWorktree(ctx, cache, code, r.Branch) {
			return errors.New("worktree path is occupied by another repository or branch")
		}
		return nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return errors.New("could not inspect the worktree path")
	}
	if hasRef(ctx, cache, "refs/heads/"+r.Branch) {
		_, err := git(ctx, cache, "worktree", "add", "--", code, r.Branch)
		return err
	}
	start := "refs/remotes/origin/" + r.Branch
	if !hasRef(ctx, cache, start) {
		start = "HEAD"
		if r.BaseBranch != "" {
			start = "refs/remotes/origin/" + r.BaseBranch
			if _, err := git(ctx, cache, "check-ref-format", "refs/heads/"+r.BaseBranch); err != nil || !hasRef(ctx, cache, start) {
				return errors.New("baseline branch does not exist")
			}
		}
	}
	_, err := git(ctx, cache, "worktree", "add", "-b", r.Branch, "--", code, start)
	return err
}

func isWorktree(ctx context.Context, cache, code, branch string) bool {
	top, topErr := git(ctx, code, "rev-parse", "--show-toplevel")
	common, commonErr := git(ctx, code, "rev-parse", "--path-format=absolute", "--git-common-dir")
	head, headErr := git(ctx, code, "symbolic-ref", "--quiet", "HEAD")
	return topErr == nil && pathKey(top) == pathKey(code) && commonErr == nil &&
		pathKey(common) == pathKey(filepath.Join(cache, ".git")) && headErr == nil && head == "refs/heads/"+branch
}

func hasRef(ctx context.Context, dir, ref string) bool {
	_, err := git(ctx, dir, "show-ref", "--verify", "--quiet", ref)
	return err == nil
}

func (m *Manager) makeDirectories(relative string) error {
	path := ""
	for _, name := range strings.Split(relative, string(filepath.Separator)) {
		path = filepath.Join(path, name)
		if err := makeDirectory(m.root, path); err != nil {
			return err
		}
	}
	return nil
}

func writeRoutingFile(shared *os.Root) error {
	const file = "CLAUDE.local.md"
	const routing = "<!-- DevMind runner -->\n# 工作区说明\n\n" +
		"本目录是项目与用户共享的工作区根。请按会话首条消息的【代码目录】进入本会话的 worktree，" +
		"阅读该目录的 CLAUDE.local.md，并在其中执行 Git 命令、修改代码和保存产出。\n" +
		"main/ 是克隆缓存。其他 worktrees/ 子目录属于其他会话。\n"
	if body, err := shared.ReadFile(file); err == nil && string(body) == routing {
		return nil
	}
	temp := ".routing-" + rand.Text()
	if err := shared.WriteFile(temp, []byte(routing), 0600); err != nil {
		return errors.New("could not write workspace routing instructions")
	}
	defer shared.Remove(temp)
	if err := shared.Rename(temp, file); err != nil {
		return errors.New("could not publish workspace routing instructions")
	}
	return nil
}

func makeDirectory(root *os.Root, path string) error {
	if err := root.Mkdir(path, 0700); err != nil && !errors.Is(err, os.ErrExist) {
		return err
	}
	info, err := root.Lstat(path)
	if err != nil || !info.IsDir() {
		return errors.New("workspace path must be a directory")
	}
	return nil
}

func validComponent(value string) bool {
	switch strings.ToLower(value) {
	case ".", "..", "main", "sessions", "builds", "_chat", "_session", "work", "worktrees":
		return false
	}
	return workspaceID.MatchString(value) && filepath.IsLocal(value) && !strings.HasSuffix(value, ".")
}

func excludePlatformFiles(shared *os.Root) error {
	const path = "main/.git/info/exclude"
	existing, err := shared.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("could not read Git worktree excludes")
	}
	content := string(existing)
	missing := make([]string, 0)
	for _, entry := range []string{"/.runner-pid", "CLAUDE.local.md", ".devmind/", ".claude/settings.local.json", ".claude/skills/"} {
		if !strings.Contains("\n"+content+"\n", "\n"+entry+"\n") {
			missing = append(missing, entry)
		}
	}
	if len(missing) > 0 {
		if err := shared.WriteFile(path, []byte(strings.TrimRight(content, "\n")+"\n"+strings.Join(missing, "\n")+"\n"), 0600); err != nil {
			return errors.New("could not update Git worktree excludes")
		}
	}
	return nil
}

func git(ctx context.Context, dir string, args ...string) (string, error) {
	return runGit(ctx, time.Minute, dir, nil, args...)
}

func (r Repository) networkGit(ctx context.Context, timeout time.Duration, dir string, args ...string) (string, error) {
	var env []string
	if r.Token != "" {
		auth := base64.StdEncoding.EncodeToString([]byte("oauth2:" + r.Token))
		env = []string{"GIT_CONFIG_COUNT=2", "GIT_CONFIG_KEY_0=http." + r.RemoteURL + ".extraHeader",
			"GIT_CONFIG_VALUE_0=Authorization: Basic " + auth,
			"GIT_CONFIG_KEY_1=http.followRedirects", "GIT_CONFIG_VALUE_1=false"}
	}
	return runGit(ctx, timeout, dir, env, args...)
}

func runGit(ctx context.Context, timeout time.Duration, dir string, env []string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, "git", append([]string{"-c", "core.longpaths=true"}, args...)...)
	cmd.Dir = dir
	cmd.Env = append(cmd.Environ(), "GIT_TERMINAL_PROMPT=0", "GIT_ALLOW_PROTOCOL=file:http:https:ssh")
	cmd.Env = append(cmd.Env, env...)
	cmd.WaitDelay = 2 * time.Second
	attach, release, err := process.Prepare(cmd)
	if err != nil {
		return "", errors.New("could not contain Git process")
	}
	defer release()
	var output strings.Builder
	cmd.Stdout = &output
	if err := cmd.Start(); err != nil {
		return "", errors.New("could not start Git")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return "", errors.New("could not contain Git process")
	}
	if err := cmd.Wait(); err != nil {
		return "", fmt.Errorf("git %s failed", args[0])
	}
	return strings.TrimSpace(output.String()), nil
}
