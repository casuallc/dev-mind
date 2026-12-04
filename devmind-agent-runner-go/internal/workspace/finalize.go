package workspace

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"
)

type FinalizeOptions struct {
	DiscardChanges, DeleteRemoteBranch bool
	AuthorName, AuthorEmail            string
}

// Finalize merges each session branch into its freshly fetched baseline.
// Repositories that already succeeded can be retried independently of failures.
func (m *Manager) Finalize(ctx context.Context, project, owner, key string, repos []Repository,
	opts FinalizeOptions) (string, error) {
	if strings.ContainsAny(opts.AuthorName+opts.AuthorEmail, "\r\n\x00") {
		return "", errors.New("invalid Git merge identity")
	}
	return m.operateIdle(ctx, project, owner, key, repos, key == "", func(shared *os.Root, cache, code string, repo Repository) (string, error) {
		return m.finalizeOne(ctx, shared, cache, code, repo, key != "", opts)
	})
}

func (m *Manager) finalizeOne(ctx context.Context, shared *os.Root, cachePath, codePath string, repo Repository,
	keepWorktree bool, opts FinalizeOptions) (string, error) {
	cache := filepath.Join(shared.Name(), cachePath)
	unlock, err := m.lockCache(ctx, cache)
	if err != nil {
		return "", err
	}
	defer unlock()
	if err := repo.verifyCache(ctx, shared, cachePath); err != nil {
		return "", err
	}
	sessionRef, baseRef := "refs/heads/"+repo.Branch, "refs/heads/"+repo.BaseBranch
	if _, err := git(ctx, cache, "check-ref-format", sessionRef); err != nil || sessionRef == baseRef {
		return "", errors.New("invalid session branch for workspace finalize")
	}
	if _, err := git(ctx, cache, "check-ref-format", baseRef); err != nil {
		return "", errors.New("missing or invalid baseline branch")
	}
	code := filepath.Join(shared.Name(), codePath)
	if info, err := shared.Lstat(codePath); errors.Is(err, os.ErrNotExist) {
		present, err := localBranchExists(ctx, cache, sessionRef)
		if err != nil {
			return "", err
		}
		if !present {
			return "该库已收口（worktree 与本地分支均已移除），跳过", nil
		}
		if !keepWorktree {
			// A prior attempt can push successfully and remove the worktree,
			// then fail before deleting the branch. Verify the remote baseline
			// contains the branch before completing the interrupted cleanup.
			base, err := fetchFinalizeBase(ctx, cache, repo, baseRef)
			if err != nil {
				return "", err
			}
			if _, err := git(ctx, cache, "merge-base", "--is-ancestor", sessionRef, base); err == nil {
				if _, err := git(ctx, cache, "branch", "-D", "--", repo.Branch); err != nil {
					return "", err
				}
				return "已确认会话分支并入基线，完成残留本地分支清理", nil
			}
		}
		return "", errors.New("固定 worktree 不存在但本地会话分支仍在")
	} else if err != nil || !info.IsDir() || !isWorktree(ctx, cache, code, repo.Branch) {
		return "", errors.New("worktree belongs to another repository or branch")
	}
	if err := excludePlatformFiles(shared, filepath.Join(cachePath, ".git", "info", "exclude")); err != nil {
		return "", err
	}
	detail, err := prepareFinalizeWorktree(ctx, code, opts.DiscardChanges)
	if err != nil {
		return "", err
	}
	base, err := fetchFinalizeBase(ctx, cache, repo, baseRef)
	if err != nil {
		return detail, err
	}
	sessionHead, err := git(ctx, cache, "rev-parse", "--verify", sessionRef+"^{commit}")
	if err != nil {
		return detail, errors.New("could not resolve the session branch")
	}
	detail += mergeManifest(ctx, cache, base, sessionHead, repo.Token)
	newBase, warning, err := mergeAndPush(ctx, shared, cache, repo, base, sessionHead, baseRef, opts)
	detail += warning
	if err != nil {
		return detail, err
	}
	detail += "已合并 " + repo.Branch + " → " + repo.BaseBranch + " 并推送基线\n"
	detail += finishRemoteBranch(ctx, cache, repo, sessionRef, sessionHead, newBase, opts.DeleteRemoteBranch)
	if keepWorktree {
		if _, err := git(ctx, code, "merge", "--ff-only", newBase); err != nil {
			detail += "工作树已保留，自动前进到新基线失败\n"
		} else {
			detail += "工作树已保留并前进到基线 " + repo.BaseBranch + "\n"
		}
		return strings.TrimSpace(detail), nil
	}
	if err := removeFinalizedWorktree(ctx, cache, code, repo.Branch, newBase); err != nil {
		return strings.TrimSpace(detail + "基线已推送，清理旧工作区失败，可重试收口\n"), err
	}
	return strings.TrimSpace(detail + "已删除固定 worktree 与本地分支 " + repo.Branch), nil
}

func fetchFinalizeBase(ctx context.Context, cache string, repo Repository, baseRef string) (string, error) {
	remoteBase := "refs/remotes/origin/" + repo.BaseBranch
	if _, err := repo.networkGit(ctx, 5*time.Minute, cache, "fetch", "--no-tags", "origin", "+"+baseRef+":"+remoteBase); err != nil {
		return "", fmt.Errorf("拉取基线失败: %w", err)
	}
	base, err := git(ctx, cache, "rev-parse", "--verify", remoteBase+"^{commit}")
	if err != nil {
		return "", errors.New("could not resolve fetched baseline")
	}
	return base, nil
}

func localBranchExists(ctx context.Context, cache, ref string) (bool, error) {
	local, err := git(ctx, cache, "for-each-ref", "--format=%(refname)", ref)
	return local == ref, err
}

func prepareFinalizeWorktree(ctx context.Context, code string, discard bool) (string, error) {
	status, err := git(ctx, code, "status", "--porcelain=v1", "-z")
	if err != nil || status == "" {
		return "", err
	}
	if !discard {
		return "", errors.New("工作区存在未提交改动（已保留），请先提交或勾选「丢弃未提交改动」重试")
	}
	if _, err := git(ctx, code, "reset", "--hard", "HEAD"); err != nil {
		return "", err
	}
	if _, err := git(ctx, code, "clean", "-fd"); err != nil {
		return "", err
	}
	return "已丢弃未提交改动\n", nil
}

func mergeAndPush(ctx context.Context, shared *os.Root, cache string, repo Repository,
	base, sessionHead, baseRef string, opts FinalizeOptions) (sha, warning string, err error) {
	tmp, err := os.MkdirTemp(shared.Name(), ".finalize-")
	if err != nil {
		return "", "", errors.New("could not create temporary merge workspace")
	}
	defer func() {
		cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 20*time.Second)
		defer cancel()
		_, removeErr := git(cleanup, cache, "worktree", "remove", "--force", "--", tmp)
		if removeErr != nil {
			if err := shared.Remove(filepath.Base(tmp)); err != nil && !errors.Is(err, os.ErrNotExist) {
				warning = "临时合并 worktree 清理失败\n"
			}
		}
	}()
	if _, err := git(ctx, cache, "worktree", "add", "--detach", "--", tmp, base); err != nil {
		return "", "", fmt.Errorf("临时合并工作区创建失败: %w", err)
	}
	name, email := strings.TrimSpace(opts.AuthorName), strings.TrimSpace(opts.AuthorEmail)
	if name == "" {
		name = "devmind"
	}
	if email == "" {
		email = "devmind@runner.local"
	}
	env := []string{"GIT_AUTHOR_NAME=" + name, "GIT_AUTHOR_EMAIL=" + email,
		"GIT_COMMITTER_NAME=" + name, "GIT_COMMITTER_EMAIL=" + email}
	if _, err := runGit(ctx, time.Minute, tmp, env, "merge", "--ff", "--no-edit", "--no-gpg-sign",
		"-m", "merge: 会话分支 "+repo.Branch+" 收口", sessionHead); err != nil {
		if ctx.Err() != nil {
			return "", "", ctx.Err()
		}
		if conflicts, _ := git(ctx, tmp, "diff", "--no-ext-diff", "--no-textconv",
			"--name-only", "--diff-filter=U"); conflicts != "" {
			return "", "", errors.New("合并到基线存在冲突（原工作区已保留）: " + safeGitDetail(conflicts, repo.Token))
		}
		return "", "", fmt.Errorf("合并到基线失败（原工作区已保留）: %w", err)
	}
	sha, err = git(ctx, tmp, "rev-parse", "--verify", "HEAD")
	if err != nil {
		return "", "", errors.New("could not resolve merged baseline")
	}
	// A normal push lets Git reject non-fast-forward updates. Retry always
	// fetches the latest baseline and recomputes the merge from the worktree.
	if _, err := repo.networkGit(ctx, 5*time.Minute, tmp, "push", "origin", "HEAD:"+baseRef); err != nil {
		return "", "", fmt.Errorf("推送基线失败（原工作区已保留，请重试收口）: %w", err)
	}
	return sha, "", nil
}

func finishRemoteBranch(ctx context.Context, cache string, repo Repository, ref, sessionHead, base string, deleteRemote bool) string {
	if deleteRemote {
		remote, err := repo.remoteBranchTip(ctx, cache, ref)
		if err == nil && remote != "" {
			if _, err := git(ctx, cache, "merge-base", "--is-ancestor", remote, base); err != nil {
				return "远端会话分支未确认并入本次基线，已保留\n"
			}
			err = repo.deleteRemoteBranchAt(ctx, cache, ref, remote)
		}
		if err != nil {
			return "远端会话分支删除失败（基线已推送）: " + err.Error() + "\n"
		}
		return "远端会话分支已清理\n"
	}
	if _, err := repo.networkGit(ctx, time.Minute, cache, "push", "origin", sessionHead+":"+ref); err != nil {
		return "会话分支推送失败（基线已推送）: " + err.Error() + "\n"
	}
	return ""
}

func removeFinalizedWorktree(ctx context.Context, cache, code, branch, base string) error {
	if !isWorktree(ctx, cache, code, branch) {
		return errors.New("worktree changed after the baseline push")
	}
	if _, err := git(ctx, cache, "merge-base", "--is-ancestor", "refs/heads/"+branch, base); err != nil {
		return errors.New("session branch has commits outside the pushed baseline")
	}
	if _, err := git(ctx, cache, "worktree", "remove", "--", code); err != nil {
		return err
	}
	_, err := git(ctx, cache, "branch", "-D", "--", branch)
	return err
}

func mergeManifest(ctx context.Context, cache, base, ref, token string) string {
	const maxCommits = 30
	span := base + ".." + ref
	count, err := git(ctx, cache, "rev-list", "--count", span)
	if err == nil && count == "0" {
		return "并入基线提交 0 个（基线已包含会话分支全部提交）\n"
	}
	var detail strings.Builder
	log, err := git(ctx, cache, "log", "--no-decorate", "--format=%h%x09%an%x09%ad%x09%s",
		"--date=iso-strict", "-n", strconv.Itoa(maxCommits), span)
	if err == nil && log != "" {
		total, _ := strconv.Atoi(count)
		if total <= 0 {
			count = "若干"
		}
		detail.WriteString("并入基线提交 " + count + " 个：\n" + safeGitDetail(log, token) + "\n")
		if total > maxCommits {
			detail.WriteString(fmt.Sprintf("… 其余 %d 个省略\n", total-maxCommits))
		}
	}
	stat, err := git(ctx, cache, "diff", "--no-ext-diff", "--no-textconv", "--shortstat", base+"..."+ref)
	if err == nil && stat != "" {
		detail.WriteString("变更统计：" + safeGitDetail(stat, token) + "\n")
	}
	return detail.String()
}

func safeGitDetail(s, token string) string {
	const limit = 16 << 10
	if token != "" {
		s = strings.ReplaceAll(s, token, "[redacted]")
	}
	if len(s) <= limit {
		return s
	}
	end := limit
	for end > 0 && !utf8.RuneStart(s[end]) {
		end--
	}
	return s[:end] + "…"
}
