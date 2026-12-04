package workspace

import (
	"context"
	"errors"
	"io"
	"os"
	"sort"
	"strconv"
	"strings"
	"time"
)

type Snapshot struct {
	GitAvailable bool        `json:"gitAvailable"`
	Repos        []repoState `json:"repos"`
	Total        totals      `json:"total"`
	TS           int64       `json:"ts"`
}

type totals struct {
	Files int `json:"files"`
	Adds  int `json:"adds"`
	Dels  int `json:"dels"`
}

type repoState struct {
	Name    string   `json:"name"`
	Branch  string   `json:"branch"`
	Changes []change `json:"changes"`
	Error   string   `json:"error,omitempty"`
}

type change struct {
	Path string `json:"path"`
	Code string `json:"code"`
	Adds *int   `json:"adds,omitempty"`
	Dels *int   `json:"dels,omitempty"`
}

func (v *View) Status(ctx context.Context) (Snapshot, error) {
	root, err := v.open()
	if err != nil {
		return Snapshot{}, err
	}
	defer root.Close()
	return collectSnapshot(ctx, root)
}

func collectSnapshot(ctx context.Context, root *os.Root) (Snapshot, error) {
	result := Snapshot{TS: time.Now().UnixMilli(), Repos: make([]repoState, 0)}
	names, err := repositoryNames(ctx, root)
	if err != nil {
		return result, err
	}
	result.GitAvailable = len(names) > 0
	for _, name := range names {
		if err := ctx.Err(); err != nil {
			return result, err
		}
		row := readRepoState(ctx, root, name)
		result.Repos = append(result.Repos, row)
		result.Total.Files += len(row.Changes)
		for _, entry := range row.Changes {
			if entry.Adds != nil {
				result.Total.Adds += *entry.Adds
				result.Total.Dels += *entry.Dels
			}
		}
	}
	return result, nil
}

func repositoryNames(ctx context.Context, root *os.Root) ([]string, error) {
	if isGitDirectory(root) {
		return []string{""}, nil
	}
	file, err := root.Open(".")
	if err != nil {
		return nil, errors.New("could not scan workspace repositories")
	}
	defer file.Close()
	var names []string
	for {
		if err := ctx.Err(); err != nil {
			return nil, err
		}
		entries, err := file.ReadDir(128)
		for _, item := range entries {
			if !item.IsDir() {
				continue
			}
			dir, openErr := openViewRepo(root, item.Name())
			if openErr == nil {
				dir.Close()
				names = append(names, item.Name())
			}
		}
		if errors.Is(err, io.EOF) {
			sort.Strings(names)
			return names, nil
		}
		if err != nil {
			return nil, errors.New("could not scan workspace repositories")
		}
	}
}

func isGitDirectory(root *os.Root) bool {
	info, err := root.Lstat(".git")
	return err == nil && (info.IsDir() || info.Mode().IsRegular())
}

func openViewRepo(root *os.Root, name string) (*os.Root, error) {
	rel := "."
	if name != "" {
		var err error
		rel, err = viewPath(name, false)
		if err != nil || strings.Contains(rel, "/") {
			return nil, errors.New("invalid workspace repository name")
		}
	}
	dir, err := openViewDir(root, rel)
	if err != nil {
		return nil, err
	}
	if !isGitDirectory(dir) {
		dir.Close()
		return nil, errors.New("workspace path is not a Git repository")
	}
	return dir, nil
}

func readRepoState(ctx context.Context, root *os.Root, name string) repoState {
	row := repoState{Name: name, Changes: make([]change, 0)}
	repo, err := openViewRepo(root, name)
	if err != nil {
		row.Error = err.Error()
		return row
	}
	defer repo.Close()
	branch, _ := viewGit(ctx, repo, "rev-parse", "--abbrev-ref", "HEAD")
	row.Branch = strings.TrimSpace(branch)
	porcelain, err := viewGit(ctx, repo, "status", "--porcelain=v1", "-z")
	if err != nil {
		row.Error = err.Error()
		return row
	}
	row.Changes = parseChanges(porcelain)
	if len(row.Changes) == 0 {
		return row
	}
	counts := make(map[string][2]int)
	for _, args := range [][]string{
		{"diff", "--no-ext-diff", "--no-textconv", "--numstat", "-z"},
		{"diff", "--no-ext-diff", "--no-textconv", "--numstat", "-z", "--cached"},
	} {
		if raw, err := viewGit(ctx, repo, args...); err == nil {
			mergeNumstat(counts, raw)
		}
	}
	for i := range row.Changes {
		if stat, ok := counts[row.Changes[i].Path]; ok {
			row.Changes[i].Adds, row.Changes[i].Dels = &stat[0], &stat[1]
		}
	}
	return row
}

func parseChanges(raw string) []change {
	records := strings.Split(raw, "\x00")
	changes := make([]change, 0, len(records)-1)
	for i := 0; i < len(records); i++ {
		line := records[i]
		if len(line) < 4 {
			continue
		}
		code, path := line[:2], line[3:]
		// In -z output the destination comes first, then the old path.
		if strings.ContainsAny(code, "RC") {
			i++
		}
		changes = append(changes, change{Path: path, Code: code})
	}
	return changes
}

func mergeNumstat(counts map[string][2]int, raw string) {
	records := strings.Split(raw, "\x00")
	for i := 0; i < len(records); i++ {
		parts := strings.SplitN(records[i], "\t", 3)
		if len(parts) != 3 {
			continue
		}
		name := parts[2]
		if name == "" {
			// For a rename/copy the old and new paths are separate records.
			if i+2 >= len(records) {
				return
			}
			name = records[i+2]
			i += 2
		}
		adds, errA := strconv.Atoi(parts[0])
		dels, errD := strconv.Atoi(parts[1])
		if errA == nil && errD == nil {
			prev := counts[name]
			counts[name] = [2]int{prev[0] + adds, prev[1] + dels}
		}
	}
}

type diffResult struct {
	Untracked bool   `json:"untracked"`
	Diff      string `json:"diff"`
}

func viewDiff(ctx context.Context, root *os.Root, repo, name string) (diffResult, error) {
	rel, err := viewPath(name, false)
	if err != nil {
		return diffResult{}, err
	}
	dir, err := openViewRepo(root, repo)
	if err != nil {
		return diffResult{}, err
	}
	defer dir.Close()
	// ls-files alone omits files whose deletion is already staged. HEAD
	// lookup preserves the combined diff for those paths as well.
	tracked, err := viewGit(ctx, dir, "ls-files", "-z", "--", rel)
	if err != nil {
		return diffResult{}, err
	}
	if tracked == "" {
		base, err := viewGit(ctx, dir, "ls-tree", "-rz", "HEAD", "--", rel)
		if err != nil {
			return diffResult{}, err
		}
		if base == "" {
			return diffResult{Untracked: true}, nil
		}
	}
	diff, err := viewGit(ctx, dir, "diff", "--no-ext-diff", "--no-textconv", "HEAD", "--", rel)
	return diffResult{Diff: diff}, err
}

func viewGit(ctx context.Context, dir *os.Root, args ...string) (string, error) {
	env := []string{"GIT_OPTIONAL_LOCKS=0", "GIT_LITERAL_PATHSPECS=1", "GIT_CONFIG_COUNT=1",
		"GIT_CONFIG_KEY_0=core.fsmonitor", "GIT_CONFIG_VALUE_0=false"}
	return readGit(ctx, 30*time.Second, dir.Name(), env, args...)
}
