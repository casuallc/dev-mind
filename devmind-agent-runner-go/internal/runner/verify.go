package runner

import (
	"context"
	"errors"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/execjob"
	"devmind-agent-runner-go/internal/protocol"
	verifypkg "devmind-agent-runner-go/internal/verify"
	"devmind-agent-runner-go/internal/workspace"
)

const verifyHTTPTimeout = 10 * time.Minute

type verifyResult struct {
	fileCount    *int
	filesChanged *int
}

// startVerify is called with runner.mu held. All Git, HTTP and process work is
// performed after releasing the control dispatch lock.
func (r *runner) startVerify(ctx context.Context, link *control.Link, command protocol.Command) {
	requestID := command.RequestID
	ack := frame{"type": "verify_ack", "requestId": requestID, "ok": false}
	if r.verifyJobs == nil {
		r.verifyJobs = make(map[string]struct{})
	}
	key := requestID
	if key == "" {
		key = command.Type + ":" + strconv.FormatInt(verifyRunID(command), 10)
	}
	if _, exists := r.verifyJobs[key]; exists {
		return
	}
	if len(r.verifyJobs) >= maxPendingExecutions {
		ack["error"] = "Runner verify capacity reached"
		link.Send(ack)
		return
	}
	var proxy *protocol.NodeProxy
	var token string
	switch req := command.Payload.(type) {
	case *protocol.VerifyPush:
		proxy, token = req.Proxy, req.Token
	case *protocol.VerifyPack:
		proxy, token = req.Proxy, req.Token
	case *protocol.VerifyPatch:
		proxy = req.Proxy
	default:
		return
	}
	if !r.applyProxy(proxy) {
		ack["error"] = "Invalid node proxy"
		link.Send(ack)
		return
	}
	proxySnapshot := r.nodeProxy.Load()
	r.verifyJobs[key] = struct{}{}
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		jobCtx, cancel := context.WithCancel(ctx)
		defer cancel()
		send := func(message frame) {
			deadline, stop := context.WithTimeout(ctx, 15*time.Second)
			defer stop()
			if !link.SendWait(deadline, message) {
				cancel()
			}
		}
		emit := func(_, chunk string) {
			chunk = protocol.RedactToken(chunk, r.token)
			chunk = protocol.RedactToken(chunk, token)
			send(frame{"type": "verify_log", "requestId": requestID, "chunk": chunk})
		}
		var result verifyResult
		var err error
		switch req := command.Payload.(type) {
		case *protocol.VerifyPush:
			err = r.executeVerifyPush(workspace.WithGitProxy(jobCtx, proxySnapshot.For("git")), req, emit)
		case *protocol.VerifyPack:
			result, err = r.executeVerifyPack(workspace.WithGitProxy(jobCtx, proxySnapshot.For("git")), req, proxySnapshot.For("exec"), emit)
		case *protocol.VerifyPatch:
			result, err = r.executeVerifyPatch(jobCtx, req, emit)
		}
		r.mu.Lock()
		delete(r.verifyJobs, key)
		r.mu.Unlock()
		if err != nil {
			message := protocol.RedactToken(err.Error(), r.token)
			ack["error"] = protocol.RedactToken(message, token)
		} else {
			ack["ok"] = true
			if result.fileCount != nil {
				ack["fileCount"] = *result.fileCount
			}
			if result.filesChanged != nil {
				ack["filesChanged"] = *result.filesChanged
			}
		}
		send(ack)
	}()
}

func verifyRunID(command protocol.Command) int64 {
	switch req := command.Payload.(type) {
	case *protocol.VerifyPush:
		return req.RunID
	case *protocol.VerifyPack:
		return req.RunID
	case *protocol.VerifyPatch:
		return req.RunID
	}
	return 0
}

func verifyTimeout(seconds int64, fallback time.Duration) (time.Duration, error) {
	if seconds == 0 {
		return fallback, nil
	}
	if seconds < 1 || seconds > (math.MaxInt64/int64(time.Second))-120 {
		return 0, errors.New("invalid verify timeout")
	}
	return time.Duration(seconds) * time.Second, nil
}

func (r *runner) executeVerifyPush(ctx context.Context, req *protocol.VerifyPush, emit func(string, string)) error {
	timeout, err := verifyTimeout(req.TimeoutSec, 5*time.Minute)
	if err != nil {
		return err
	}
	outcome := r.workspaces.VerifyPush(ctx, req.ProjectID, req.WorkspaceOwner, req.WorkspaceKey,
		req.RemoteURL, req.Branch, req.Token, timeout)
	if outcome.Output != "" {
		emit("stdout", outcome.Output)
	}
	if outcome.Err != nil {
		tail := []rune(outcome.Output)
		if len(tail) > 300 {
			tail = tail[len(tail)-300:]
		}
		if len(tail) != 0 {
			return fmt.Errorf("%w: %s", outcome.Err, string(tail))
		}
		return outcome.Err
	}
	emit("stdout", "[runner] 需求分支已推送: "+req.Branch)
	return nil
}

type preparedVerifyStep struct {
	name, workingDir string
	command          execjob.Command
}

func (r *runner) executeVerifyPack(ctx context.Context, req *protocol.VerifyPack, proxy string,
	emit func(string, string)) (verifyResult, error) {
	if strings.TrimSpace(req.OutputDir) == "" || len(req.Steps) == 0 {
		return verifyResult{}, errors.New("verify_pack requires outputDir and at least one build step")
	}
	timeout, err := verifyTimeout(req.TimeoutSec, 30*time.Minute)
	if err != nil {
		return verifyResult{}, err
	}
	steps := make([]preparedVerifyStep, 0, len(req.Steps))
	needsScratch := false
	for _, step := range req.Steps {
		command, err := execjob.Prepare(step.Command, r.execAllowlist, r.execShell)
		if err != nil {
			return verifyResult{}, fmt.Errorf("verify step %s: %w", step.Name, err)
		}
		needsScratch = needsScratch || command.NeedsScratch()
		steps = append(steps, preparedVerifyStep{name: step.Name, workingDir: step.WorkingDir, command: command})
	}
	values, err := execjob.Environment(proxyEnvironment(req.Env, proxy, false))
	if err != nil {
		return verifyResult{}, err
	}
	jobCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	base, err := r.workspaces.OpenVerify(jobCtx, req.ProjectID, req.WorkspaceKey, req.Branch, req.CommitSHA,
		workspace.Repository{RemoteURL: req.RemoteURL, Branch: req.Branch, Token: req.Token})
	if err != nil {
		return verifyResult{}, err
	}
	defer base.Close()
	var scratch *workspace.Directory
	if needsScratch {
		scratch, err = r.workspaces.NewExecScratch()
		if err != nil {
			return verifyResult{}, err
		}
		defer scratch.Close()
	}
	var scratchRoot *os.Root
	if scratch != nil {
		scratchRoot = scratch.Root
	}
	for _, step := range steps {
		dir, err := workspace.OpenChildDirectory(base.Root, strings.ReplaceAll(step.workingDir, `\`, "/"))
		if err != nil {
			return verifyResult{}, errors.New("invalid verify step working directory")
		}
		emit("stdout", "[runner] 执行构建步骤: "+step.name)
		code, runErr := step.command.Run(jobCtx, dir.Name(), scratchRoot, values, nil, emit)
		dir.Close()
		if runErr != nil {
			return verifyResult{}, fmt.Errorf("verify step %s: %w", step.name, runErr)
		}
		if code != 0 {
			return verifyResult{}, fmt.Errorf("verify step %s exited with code %d", step.name, code)
		}
	}
	output, err := workspace.OpenChildDirectory(base.Root, strings.ReplaceAll(req.OutputDir, `\`, "/"))
	if err != nil {
		return verifyResult{}, errors.New("invalid verify output directory")
	}
	defer output.Close()
	if scratch == nil {
		scratch, err = r.workspaces.NewExecScratch()
		if err != nil {
			return verifyResult{}, err
		}
		defer scratch.Close()
	}
	archive, err := scratch.Root.OpenFile("verify-bundle.zip", os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return verifyResult{}, errors.New("could not create the verify bundle")
	}
	manifest, packErr := verifypkg.Pack(output, archive, req.BundleMaxBytes)
	closeErr := archive.Close()
	if packErr != nil || closeErr != nil {
		return verifyResult{}, errors.Join(packErr, closeErr)
	}
	archive, err = scratch.Root.Open("verify-bundle.zip")
	if err != nil {
		return verifyResult{}, errors.New("could not reopen the verify bundle")
	}
	defer archive.Close()
	info, err := archive.Stat()
	if err != nil {
		return verifyResult{}, errors.New("could not inspect the verify bundle")
	}
	emit("stdout", fmt.Sprintf("[runner] 上传产物包: %d 个文件", len(manifest.Files)))
	if err := r.transfers.UploadArtifact(jobCtx, verifyBundlePath(req.RunID), archive, info.Size(), verifyHTTPTimeout); err != nil {
		return verifyResult{}, err
	}
	count := len(manifest.Files)
	return verifyResult{fileCount: &count}, nil
}

func verifyBundlePath(runID int64) string {
	return "/api/agent/verify/runs/" + strconv.FormatInt(runID, 10) + "/bundle"
}

func (r *runner) executeVerifyPatch(ctx context.Context, req *protocol.VerifyPatch,
	emit func(string, string)) (result verifyResult, err error) {
	if req.RunID <= 0 || strings.TrimSpace(req.PatchDir) == "" || !filepath.IsAbs(req.PatchDir) {
		return result, errors.New("verify_patch requires a runId and an absolute patchDir")
	}
	timeout, err := verifyTimeout(req.TimeoutSec, 10*time.Minute)
	if err != nil {
		return result, err
	}
	var pre, post *execjob.Command
	prepareHook := func(script string) (*execjob.Command, error) {
		if strings.TrimSpace(script) == "" {
			return nil, nil
		}
		command, err := execjob.Prepare(script, r.execAllowlist, r.execShell)
		if err != nil {
			return nil, err
		}
		return &command, nil
	}
	pre, err = prepareHook(req.PreHook)
	if err != nil {
		return result, fmt.Errorf("invalid pre_hook: %w", err)
	}
	post, err = prepareHook(req.PostHook)
	if err != nil {
		return result, fmt.Errorf("invalid post_hook: %w", err)
	}
	state, err := r.workspaces.OpenVerifyManifests(req.ManifestKey)
	if err != nil {
		return result, err
	}
	defer state.Close()
	target, err := os.OpenRoot(filepath.Clean(req.PatchDir))
	if err != nil {
		return result, errors.New("verify patch directory does not exist")
	}
	defer target.Close()
	jobCtx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	var scratch *workspace.Directory
	if (pre != nil && pre.NeedsScratch()) || (post != nil && post.NeedsScratch()) {
		scratch, err = r.workspaces.NewExecScratch()
		if err != nil {
			return result, err
		}
		defer scratch.Close()
	}
	var scratchRoot *os.Root
	if scratch != nil {
		scratchRoot = scratch.Root
	}
	preDone, postAttempted, copyStarted := false, false, false
	runHook := func(hookCtx context.Context, command *execjob.Command) error {
		code, err := command.Run(hookCtx, target.Name(), scratchRoot, nil, nil, emit)
		if err != nil {
			return err
		}
		if code != 0 {
			return fmt.Errorf("hook exited with code %d", code)
		}
		return nil
	}
	// Recovery is registered after scratch creation, so its deferred hook runs
	// before the scratch directory is removed.
	defer func() {
		if err == nil {
			return
		}
		if copyStarted {
			err = fmt.Errorf("%w；现场可能为混合版本", err)
		}
		if preDone && !postAttempted && post != nil {
			emit("stdout", "[runner] 失败恢复：尝试 post_hook")
			recoveryCtx, stop := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Minute)
			recoveryErr := runHook(recoveryCtx, post)
			stop()
			if recoveryErr != nil {
				err = fmt.Errorf("%w；post_hook 恢复失败: %v", err, recoveryErr)
			} else {
				err = fmt.Errorf("%w；post_hook 恢复已执行", err)
			}
		}
	}()
	if pre != nil {
		emit("stdout", "[runner] 执行 pre_hook")
		if err = runHook(jobCtx, pre); err != nil {
			return result, fmt.Errorf("pre_hook failed（现场未动，仍是旧版本）: %w", err)
		}
		preDone = true
	}
	if info, statErr := target.Lstat(verifypkg.StagingName); errors.Is(statErr, os.ErrNotExist) {
		if err = target.Mkdir(verifypkg.StagingName, 0o700); err != nil {
			return result, errors.New("could not create verify staging directory")
		}
	} else if statErr != nil || !info.IsDir() || info.Mode()&os.ModeSymlink != 0 {
		return result, errors.New("unsafe verify staging directory")
	}
	runDir, err := os.MkdirTemp(filepath.Join(target.Name(), verifypkg.StagingName), "run-")
	if err != nil {
		return result, errors.New("could not create isolated verify staging directory")
	}
	defer os.RemoveAll(runDir)
	staging, err := os.OpenRoot(runDir)
	if err != nil {
		return result, errors.New("could not open isolated verify staging directory")
	}
	defer staging.Close()
	bundle, err := staging.OpenFile("bundle.zip", os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		return result, errors.New("could not create the downloaded verify bundle")
	}
	emit("stdout", "[runner] 下载产物包 run="+strconv.FormatInt(req.RunID, 10))
	_, downloadErr := r.transfers.DownloadTo(jobCtx, verifyBundlePath(req.RunID), verifypkg.DefaultMaxBytes, verifyHTTPTimeout, bundle)
	closeErr := bundle.Close()
	if downloadErr != nil || closeErr != nil {
		return result, errors.Join(downloadErr, closeErr)
	}
	bundle, err = staging.Open("bundle.zip")
	if err != nil {
		return result, errors.New("could not reopen the downloaded verify bundle")
	}
	defer bundle.Close()
	if err = staging.Mkdir("tree", 0o700); err != nil {
		return result, errors.New("could not create the verify extraction directory")
	}
	tree, err := staging.OpenRoot("tree")
	if err != nil {
		return result, errors.New("could not open the verify extraction directory")
	}
	defer tree.Close()
	newManifest, err := verifypkg.Unpack(bundle, tree, verifypkg.DefaultMaxBytes)
	if err != nil {
		return result, err
	}
	emit("stdout", fmt.Sprintf("[runner] 包校验通过: %d 个文件", len(newManifest.Files)))
	oldManifest := verifypkg.ReadLocalManifest(state, req.ManifestKey)
	copyStarted = true
	changed, err := verifypkg.Apply(target, tree, oldManifest, newManifest)
	if err != nil {
		return result, err
	}
	if err = verifypkg.WriteManifest(state, req.ManifestKey, newManifest); err != nil {
		return result, err
	}
	if post != nil {
		postAttempted = true
		emit("stdout", "[runner] 执行 post_hook")
		if err = runHook(jobCtx, post); err != nil {
			return result, fmt.Errorf("post_hook failed（文件已同步，服务恢复需人工确认）: %w", err)
		}
	}
	return verifyResult{filesChanged: &changed}, nil
}
