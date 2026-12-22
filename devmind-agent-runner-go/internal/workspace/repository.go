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
	"sync"
	"time"

	"devmind-agent-runner-go/internal/process"
)

var workspaceID = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,150}$`)

type Repository struct {
	RemoteURL, BaseBranch, Branch, Token string
	Name                                 string
}

type Managed struct {
	Directory
	Code     *os.Root
	CodePath string
	repos    []repositoryWorktree
}

type repositoryWorktree struct {
	name, cache, code, branch string
}

// WorktreeInfo describes one prepared repository worktree for protocol acks.
// A single-repository workspace reports an empty Name and Path == CodePath's
// absolute form.
type WorktreeInfo struct {
	Name, Path, Branch string
}

// Worktrees lists the prepared repositories with absolute worktree paths.
func (m *Managed) Worktrees() []WorktreeInfo {
	infos := make([]WorktreeInfo, 0, len(m.repos))
	for _, repo := range m.repos {
		infos = append(infos, WorktreeInfo{Name: repo.name, Path: repo.code, Branch: repo.branch})
	}
	return infos
}

// Changes lists the repository names with local modifications. A single
// repository uses its worktree path relative to the shared workspace.
func (m *Managed) Changes(ctx context.Context) ([]string, error) {
	var dirty []string
	var statusErr error
	for _, repo := range m.repos {
		output, err := git(ctx, repo.code, "status", "--porcelain", "--untracked-files=normal")
		statusErr = errors.Join(statusErr, err)
		if output != "" {
			name := repo.name
			if name == "" {
				name = m.CodePath
			}
			dirty = append(dirty, name)
		}
	}
	return dirty, statusErr
}

func (m *Managed) Close() error {
	return errors.Join(touchWorkspace(m.Code), m.Code.Close(), m.Directory.Close())
}

func (m *Manager) OpenRepository(ctx context.Context, project, owner, key string, repo Repository) (*Managed, error) {
	return m.OpenRepositories(ctx, project, owner, key, []Repository{repo})
}

func (m *Manager) OpenRepositories(ctx context.Context, project, owner, key string, repos []Repository) (*Managed, error) {
	if !validComponent(project) || !validComponent(owner) || (key != "" && !validComponent(key)) {
		return nil, errors.New("invalid project, workspace owner or workspace key")
	}
	multi := len(repos) > 1
	if err := validateRepositories(repos, multi); err != nil {
		return nil, err
	}
	relative := filepath.Join(project, owner)
	if err := m.makeDirectories(relative); err != nil {
		return nil, errors.New("could not create the project workspace")
	}
	shared, err := os.OpenRoot(filepath.Join(m.root.Name(), relative))
	if err != nil {
		return nil, errors.New("could not open the project workspace")
	}
	codePath := worktreePath(key)
	leaseKey := pathKey(filepath.Join(shared.Name(), codePath))
	if !m.acquire(leaseKey) {
		shared.Close()
		return nil, errors.New("worktree already has an active session")
	}
	dropLease := sync.OnceValue(func() error {
		m.active.Delete(leaseKey)
		return nil
	})
	dir := Directory{Root: shared, cleanup: dropLease}
	code, worktrees, err := m.prepareRepositories(ctx, shared, codePath, repos, multi)
	if err != nil {
		dir.Close()
		return nil, err
	}
	return &Managed{Directory: dir, Code: code, CodePath: filepath.ToSlash(codePath), repos: worktrees}, nil
}

func worktreePath(key string) string {
	if key == "" {
		return "work"
	}
	return filepath.Join("worktrees", key)
}

func validateRepositories(repos []Repository, multi bool) error {
	if len(repos) == 0 {
		return errors.New("repository workspace requires at least one repository")
	}
	names := make(map[string]struct{}, len(repos))
	for _, repo := range repos {
		if err := repo.validate(); err != nil {
			return err
		}
		if multi {
			if !validComponent(repo.Name) {
				return errors.New("invalid repository workspace name")
			}
			name := strings.ToLower(repo.Name)
			if _, exists := names[name]; exists {
				return errors.New("duplicate repository workspace name")
			}
			names[name] = struct{}{}
		}
	}
	return nil
}

func (m *Manager) prepareRepositories(ctx context.Context, shared *os.Root, codePath string, repos []Repository,
	multi bool) (_ *os.Root, _ []repositoryWorktree, err error) {
	if filepath.Dir(codePath) != "." {
		if err := makeDirectory(shared, filepath.Dir(codePath)); err != nil {
			return nil, nil, errors.New("could not create the worktrees directory")
		}
	}
	var createdAggregate bool
	if multi {
		if _, err := shared.Lstat(codePath); errors.Is(err, os.ErrNotExist) {
			createdAggregate = true
		}
		if err := makeDirectory(shared, codePath); err != nil {
			return nil, nil, errors.New("invalid aggregate workspace directory")
		}
		if _, err := shared.Lstat(filepath.Join(codePath, ".git")); !errors.Is(err, os.ErrNotExist) {
			return nil, nil, errors.New("aggregate path is occupied by a single repository workspace")
		}
	}
	var created []repositoryWorktree
	defer func() {
		if err != nil {
			cleanupCtx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
			defer cancel()
			for i := len(created) - 1; i >= 0; i-- {
				err = errors.Join(err, m.rollbackWorktree(cleanupCtx, created[i]))
			}
			if createdAggregate {
				err = errors.Join(err, shared.Remove(codePath))
			}
		}
	}()
	worktrees := make([]repositoryWorktree, 0, len(repos))
	for _, repo := range repos {
		cachePath, repoPath, name := "main", codePath, ""
		if multi {
			if err := makeDirectory(shared, repo.Name); err != nil {
				return nil, nil, errors.New("invalid repository cache directory")
			}
			cachePath = filepath.Join(repo.Name, "main")
			repoPath = filepath.Join(codePath, repo.Name)
			name = repo.Name
		}
		tree := repositoryWorktree{name: name, cache: filepath.Join(shared.Name(), cachePath),
			code: filepath.Join(shared.Name(), repoPath), branch: repo.Branch}
		fresh, err := m.prepareWorktree(ctx, shared, cachePath, repoPath, tree, repo)
		if fresh {
			created = append(created, tree)
		}
		if err != nil {
			if name != "" {
				err = fmt.Errorf("%s: %w", name, err)
			}
			return nil, nil, err
		}
		worktrees = append(worktrees, tree)
	}
	if err := writeRoutingFile(shared); err != nil {
		return nil, nil, err
	}
	code, err := os.OpenRoot(filepath.Join(shared.Name(), codePath))
	if err != nil {
		return nil, nil, errors.New("could not open the code workspace")
	}
	return code, worktrees, nil
}

func (m *Manager) lockCache(ctx context.Context, cache string) (func(), error) {
	value, _ := m.caches.LoadOrStore(pathKey(cache), make(chan struct{}, 1))
	lock := value.(chan struct{})
	select {
	case lock <- struct{}{}:
		return func() { <-lock }, nil
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (m *Manager) prepareWorktree(ctx context.Context, shared *os.Root, cachePath, codePath string,
	tree repositoryWorktree, repo Repository) (bool, error) {
	unlock, err := m.lockCache(ctx, tree.cache)
	if err != nil {
		return false, err
	}
	defer unlock()
	if err := repo.ensureCache(ctx, shared, cachePath); err != nil {
		return false, err
	}
	fresh, err := repo.ensureWorktree(ctx, shared, tree.cache, codePath)
	if err != nil {
		return false, err
	}
	tracked, err := git(ctx, tree.code, "ls-files", "--", "CLAUDE.local.md", ".devmind/docs", ".devmind/input", ".devmind/incoming")
	if err != nil || tracked != "" {
		return fresh, errors.New("could not reserve platform context paths in the worktree")
	}
	return fresh, nil
}

func (m *Manager) rollbackWorktree(ctx context.Context, tree repositoryWorktree) error {
	unlock, err := m.lockCache(ctx, tree.cache)
	if err != nil {
		return err
	}
	defer unlock()
	if !isWorktree(ctx, tree.cache, tree.code, tree.branch) {
		return errors.New("worktree rollback could not verify repository ownership")
	}
	_, err = git(ctx, tree.cache, "worktree", "remove", "--", tree.code)
	return err
}

func (r Repository) validate() error {
	if !sessionBranch(r.Branch) || strings.ContainsAny(r.Branch, "\r\n\x00") {
		return errors.New("invalid session branch")
	}
	return r.validateRemote()
}

func (r Repository) validateRemote() error {
	if r.RemoteURL == "" || strings.HasPrefix(r.RemoteURL, "-") || strings.ContainsAny(r.RemoteURL, "\r\n\x00") {
		return errors.New("invalid Git repository")
	}
	if filepath.IsAbs(r.RemoteURL) {
		if r.Token == "" {
			return nil
		}
		return errors.New("Git token requires an HTTP(S) remote")
	}
	u, err := url.Parse(r.RemoteURL)
	if err == nil && u.Scheme == "file" && u.Host == "" && u.User == nil &&
		u.RawQuery == "" && !u.ForceQuery && u.Fragment == "" && strings.HasPrefix(u.Path, "/") &&
		!strings.HasPrefix(u.Path, "//") && !strings.ContainsAny(u.Path, "\r\n\x00\\") {
		if r.Token == "" {
			return nil
		}
		return errors.New("Git token requires an HTTP(S) remote")
	}
	if err != nil || u.Hostname() == "" || u.RawQuery != "" || u.Fragment != "" ||
		(u.Scheme != "https" && u.Scheme != "http" && u.Scheme != "ssh") ||
		(u.User != nil && (u.Scheme != "ssh" || u.User.String() != u.User.Username())) {
		return errors.New("use an absolute local path, a local file URL, or an HTTP(S)/SSH Git URL without embedded credentials")
	}
	// Match the Java runner's intranet GitLab compatibility. Plain HTTP does not
	// protect the token in transit, so HTTPS remains strongly recommended.
	if r.Token != "" && u.Scheme != "https" && u.Scheme != "http" {
		return errors.New("Git token requires an HTTP(S) remote")
	}
	return nil
}

func sessionBranch(name string) bool {
	return strings.HasPrefix(name, "feature/") || strings.HasPrefix(name, "terminal/")
}

func (r Repository) ensureCache(ctx context.Context, shared *os.Root, cachePath string) error {
	cache := filepath.Join(shared.Name(), cachePath)
	if info, err := shared.Lstat(cachePath); errors.Is(err, os.ErrNotExist) {
		temp, err := os.MkdirTemp(filepath.Dir(cache), ".clone-")
		if err != nil {
			return fmt.Errorf("could not create temporary clone directory: %w", err)
		}
		defer os.RemoveAll(temp)
		if _, err := r.networkGit(ctx, 30*time.Minute, shared.Name(), "clone", "--no-local", "--", r.RemoteURL, temp); err != nil {
			return err
		}
		if err := shared.Rename(filepath.Join(filepath.Dir(cachePath), filepath.Base(temp)), cachePath); err != nil {
			return errors.New("could not publish the Git clone cache")
		}
	} else if err != nil || !info.IsDir() {
		return errors.New("invalid Git clone cache directory")
	}
	if err := r.verifyCache(ctx, shared, cachePath); err != nil {
		return err
	}
	if _, err := r.networkGit(ctx, 5*time.Minute, cache, "fetch", "--prune", "origin"); err != nil {
		return err
	}
	return excludePlatformFiles(shared, filepath.Join(cachePath, ".git", "info", "exclude"))
}

func (r Repository) verifyCache(ctx context.Context, shared *os.Root, cachePath string) error {
	if err := existingDirectories(shared, cachePath); err != nil {
		return errors.New("invalid Git clone cache directory")
	}
	if info, err := shared.Lstat(filepath.Join(cachePath, ".git")); err != nil || !info.IsDir() {
		return errors.New("clone cache has no local Git metadata directory")
	}
	cache := filepath.Join(shared.Name(), cachePath)
	check, err := git(ctx, cache, "rev-parse", "--show-toplevel")
	if err != nil || pathKey(check) != pathKey(cache) {
		return errors.New("clone cache is not a Git repository")
	}
	if origin, err := git(ctx, cache, "config", "--local", "--get", "remote.origin.url"); err != nil || origin != r.RemoteURL {
		return errors.New("clone cache origin differs from the requested repository")
	}
	return nil
}

func existingDirectories(root *os.Root, relative string) error {
	path := ""
	for _, part := range strings.Split(relative, string(filepath.Separator)) {
		path = filepath.Join(path, part)
		info, err := root.Lstat(path)
		if err != nil {
			return err
		}
		if !info.IsDir() {
			return errors.New("workspace path must be a directory")
		}
	}
	return nil
}

func (r Repository) ensureWorktree(ctx context.Context, shared *os.Root, cache, codePath string) (bool, error) {
	if _, err := git(ctx, cache, "check-ref-format", "refs/heads/"+r.Branch); err != nil || strings.HasPrefix(r.Branch, "-") {
		return false, errors.New("invalid session Git branch")
	}
	code := filepath.Join(shared.Name(), codePath)
	if info, err := shared.Lstat(codePath); err == nil {
		if !info.IsDir() || !isWorktree(ctx, cache, code, r.Branch) {
			return false, errors.New("worktree path is occupied by another repository or branch")
		}
		registry, err := registeredWorktrees(ctx, cache)
		if err != nil {
			return false, err
		}
		if registry[pathKey(code)].lockReason == sessionExpiryReason {
			return false, errors.New("session worktree is pending retention cleanup")
		}
		return false, nil
	} else if !errors.Is(err, os.ErrNotExist) {
		return false, errors.New("could not inspect the worktree path")
	}
	if hasRef(ctx, cache, "refs/heads/"+r.Branch) {
		_, err := git(ctx, cache, "worktree", "add", "--", code, r.Branch)
		return err == nil, err
	}
	start := "refs/remotes/origin/" + r.Branch
	if !hasRef(ctx, cache, start) {
		start = "HEAD"
		if r.BaseBranch != "" {
			start = "refs/remotes/origin/" + r.BaseBranch
			if _, err := git(ctx, cache, "check-ref-format", "refs/heads/"+r.BaseBranch); err != nil || !hasRef(ctx, cache, start) {
				return false, errors.New("baseline branch does not exist")
			}
		}
	}
	_, err := git(ctx, cache, "worktree", "add", "-b", r.Branch, "--", code, start)
	return err == nil, err
}

func isWorktree(ctx context.Context, cache, code, branch string) bool {
	if !belongsToCache(ctx, cache, code) {
		return false
	}
	head, err := git(ctx, code, "symbolic-ref", "--quiet", "HEAD")
	return err == nil && head == "refs/heads/"+branch
}

func belongsToCache(ctx context.Context, cache, code string) bool {
	top, topErr := git(ctx, code, "rev-parse", "--show-toplevel")
	common, commonErr := git(ctx, code, "rev-parse", "--path-format=absolute", "--git-common-dir")
	return topErr == nil && pathKey(top) == pathKey(code) && commonErr == nil &&
		pathKey(common) == pathKey(filepath.Join(cache, ".git"))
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
	case ".", "..", "main", "sessions", "builds", "verify", "_verify", "_chat", "_session", "_exec", "work", "worktrees":
		return false
	}
	return workspaceID.MatchString(value) && filepath.IsLocal(value) && !strings.HasSuffix(value, ".")
}

func excludePlatformFiles(shared *os.Root, path string) error {
	existing, err := shared.ReadFile(path)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return errors.New("could not read Git worktree excludes")
	}
	content := string(existing)
	missing := make([]string, 0)
	for _, entry := range []string{"/.runner-pid", "/.runner-pid-*", "CLAUDE.local.md", ".devmind/", ".claude/settings.local.json", ".claude/skills/"} {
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

type gitProxyKey struct{}

// WithGitProxy carries the node proxy for Git network commands without
// persisting it in repository configuration or affecting local Git commands.
func WithGitProxy(ctx context.Context, proxy string) context.Context {
	if proxy == "" {
		return ctx
	}
	return context.WithValue(ctx, gitProxyKey{}, proxy)
}

func (r Repository) networkGit(ctx context.Context, timeout time.Duration, dir string, args ...string) (string, error) {
	return r.runNetworkGit(ctx, timeout, dir, false, args...)
}

// networkGitOutput retains Git's diagnostic output for verify_push. Credentials
// still travel only in the child environment, never in argv or repository config.
func (r Repository) networkGitOutput(ctx context.Context, timeout time.Duration, dir string, args ...string) (string, error) {
	return r.runNetworkGit(ctx, timeout, dir, true, args...)
}

func (r Repository) runNetworkGit(ctx context.Context, timeout time.Duration, dir string, diagnostics bool, args ...string) (string, error) {
	secrets := []string{r.Token}
	if proxy, _ := ctx.Value(gitProxyKey{}).(string); proxy != "" {
		args = append([]string{"-c", "http.proxy=" + proxy}, args...)
		secrets = append(secrets, proxy)
		if parsed, err := url.Parse(proxy); err == nil && parsed.User != nil {
			username := parsed.User.Username()
			password, hasPassword := parsed.User.Password()
			if username != "" {
				secrets = append(secrets, username)
			}
			if hasPassword && password != "" {
				secrets = append(secrets, password)
			}
			if username != "" {
				// net/http and curl may expose Proxy-Authorization as Basic
				// base64(username:password), which does not contain either raw secret.
				secrets = append(secrets, base64.StdEncoding.EncodeToString([]byte(username+":"+password)))
			}
		}
	}
	var env []string
	if r.Token != "" {
		auth := base64.StdEncoding.EncodeToString([]byte("oauth2:" + r.Token))
		secrets = append(secrets, auth)
		env = []string{"GIT_CONFIG_COUNT=2", "GIT_CONFIG_KEY_0=http." + r.RemoteURL + ".extraHeader",
			"GIT_CONFIG_VALUE_0=Authorization: Basic " + auth,
			"GIT_CONFIG_KEY_1=http.followRedirects", "GIT_CONFIG_VALUE_1=false"}
	}
	return runGitMode(ctx, timeout, dir, env, diagnostics, secrets, args...)
}

func runGit(ctx context.Context, timeout time.Duration, dir string, env []string, args ...string) (string, error) {
	return runGitMode(ctx, timeout, dir, env, false, nil, args...)
}

func runGitMode(ctx context.Context, timeout time.Duration, dir string, env []string, diagnostics bool, secrets []string, args ...string) (string, error) {
	output, err := readGitMode(ctx, timeout, dir, env, diagnostics, secrets, args...)
	return strings.TrimSpace(output), err
}

func readGit(ctx context.Context, timeout time.Duration, dir string, env []string, args ...string) (string, error) {
	return readGitMode(ctx, timeout, dir, env, false, nil, args...)
}

func readGitMode(ctx context.Context, timeout time.Duration, dir string, env []string, diagnostics bool, secrets []string, args ...string) (string, error) {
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
	var output, diagnostic gitOutput
	cmd.Stdout = &output
	// All failures need stderr for an actionable session event. verify_push also
	// needs successful stdout/stderr output, retaining its existing behavior.
	cmd.Stderr = &diagnostic
	if diagnostics {
		cmd.Stderr = &output
	}
	if err := cmd.Start(); err != nil {
		return "", errors.New("could not start Git")
	}
	if err := attach(); err != nil {
		_ = cmd.Cancel()
		_ = cmd.Wait()
		return "", errors.New("could not contain Git process")
	}
	if err := cmd.Wait(); err != nil {
		return "", gitFailure(args, output.body.String(), diagnostic.body.String(), secrets)
	}
	if output.truncated {
		return "", errors.New("git output exceeds 2 MiB")
	}
	return output.body.String(), nil
}

type gitOutput struct {
	body      strings.Builder
	truncated bool
}

func (out *gitOutput) Write(data []byte) (int, error) {
	const limit = 2 << 20
	n := min(len(data), limit-out.body.Len())
	out.truncated = out.truncated || n < len(data)
	_, _ = out.body.Write(data[:n])
	return len(data), nil
}

// gitFailure preserves the real subcommand (not injected -c options) and a
// bounded stderr tail. Secrets are removed before the error crosses into the
// runner event stream; arguments and exit errors are deliberately not echoed.
func gitFailure(args []string, output, stderr string, secrets []string) error {
	command := "unknown"
	for i := 0; i < len(args); i++ {
		if args[i] == "-c" {
			i++ // skip the configuration value as well as the option
			continue
		}
		if args[i] != "" && !strings.HasPrefix(args[i], "-") {
			command = args[i]
			break
		}
	}
	detail := redactGitDiagnostic(strings.TrimSpace(stderr), secrets)
	if detail == "" {
		detail = redactGitDiagnostic(strings.TrimSpace(output), secrets)
	}
	const detailLimit = 2048
	runes := []rune(detail)
	if len(runes) > detailLimit {
		detail = "..." + string(runes[len(runes)-detailLimit:])
	}
	if detail != "" {
		return fmt.Errorf("git %s failed: %s", command, detail)
	}
	return fmt.Errorf("git %s failed", command)
}

func redactGitDiagnostic(text string, secrets []string) string {
	for _, secret := range secrets {
		if secret == "" {
			continue
		}
		text = strings.ReplaceAll(text, secret, "[REDACTED]")
		// URL diagnostics variously use query (+ for space) or userinfo/path
		// (%20 for space) escaping; redact both representations.
		text = strings.ReplaceAll(text, url.QueryEscape(secret), "[REDACTED]")
		text = strings.ReplaceAll(text, url.PathEscape(secret), "[REDACTED]")
		if parsed, err := url.Parse(secret); err == nil && parsed.User != nil {
			if username := parsed.User.Username(); username != "" {
				text = strings.ReplaceAll(text, username, "[REDACTED]")
				text = strings.ReplaceAll(text, url.QueryEscape(username), "[REDACTED]")
				text = strings.ReplaceAll(text, url.PathEscape(username), "[REDACTED]")
			}
			if password, ok := parsed.User.Password(); ok && password != "" {
				text = strings.ReplaceAll(text, password, "[REDACTED]")
				text = strings.ReplaceAll(text, url.QueryEscape(password), "[REDACTED]")
				text = strings.ReplaceAll(text, url.PathEscape(password), "[REDACTED]")
			}
		}
	}
	return text
}
