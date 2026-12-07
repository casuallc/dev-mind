package nodeops

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"devmind-agent-runner-go/internal/process"
)

const (
	processRecord = "proc.json"
	processPID    = "proc.pid"
	nodeTokenEnv  = "DEVMIND_RUNNER_TOKEN"
)

var (
	instanceID = regexp.MustCompile(`^[a-zA-Z0-9._-]{1,100}$`)
	appPackage = regexp.MustCompile(`^packages/pkg-[1-9][0-9]{0,18}$`)
)

type ProcessRequest struct {
	Action, InstanceID, Command string
	Workdir, PIDFile, LogFile   string
	Argv                        []string
	Env                         map[string]string
}

type ProcessResult struct {
	Status string
	PID    int
	Detail string
}

type processRecordData struct {
	InstanceID string    `json:"instanceId"`
	PID        int       `json:"pid"`
	Command    string    `json:"command"`
	StartedAt  time.Time `json:"startedAt"`
}

// ManageProcess reads the last process identity from disk on every operation.
// The caller serializes operations for an instance, including restart.
func ManageProcess(ctx context.Context, workspaceRoot string, req ProcessRequest) (ProcessResult, error) {
	name := "inst-" + req.InstanceID
	if !instanceID.MatchString(req.InstanceID) || strings.HasSuffix(req.InstanceID, ".") ||
		filepath.ToSlash(req.PIDFile) != "run/"+name+"/"+processPID {
		return ProcessResult{}, errors.New("invalid classification instance or PID path")
	}
	switch req.Action {
	case "start", "restart":
		if err := validateProcessStart(req, name); err != nil {
			return ProcessResult{}, err
		}
	case "status", "stop":
	default:
		return ProcessResult{}, errors.New("unknown classification process action")
	}
	classify, err := openClassify(workspaceRoot)
	if err != nil {
		return ProcessResult{}, err
	}
	defer classify.Close()
	run, err := openDirectory(classify, "run")
	if err != nil {
		return ProcessResult{}, err
	}
	defer run.Close()
	instance, err := openDirectory(run, name)
	if err != nil {
		return ProcessResult{}, err
	}
	defer instance.Close()
	active, err := managedIdentity(instance, req.InstanceID)
	if err != nil {
		return ProcessResult{}, err
	}
	if req.Action == "status" || (req.Action == "start" && active.PID != 0) {
		if active.PID == 0 {
			return ProcessResult{Status: "STOPPED"}, nil
		}
		return runningProcess(active), nil
	}
	if req.Action == "stop" {
		return ProcessResult{Status: "STOPPED"}, stopProcess(ctx, instance, active)
	}
	return startProcess(ctx, classify, instance, req, active)
}

func validateProcessStart(req ProcessRequest, name string) error {
	if len(req.Argv) == 0 || strings.TrimSpace(req.Argv[0]) == "" ||
		!appPackage.MatchString(filepath.ToSlash(req.Workdir)) || filepath.ToSlash(req.LogFile) != "logs/"+name+".log" {
		return errors.New("invalid classification process arguments, work directory or log path")
	}
	for _, arg := range req.Argv {
		if strings.ContainsRune(arg, 0) {
			return errors.New("invalid classification process argument")
		}
	}
	for key, value := range req.Env {
		if key == "" || strings.ContainsAny(key, "=\x00") || strings.ContainsRune(value, 0) || strings.EqualFold(key, nodeTokenEnv) {
			return errors.New("invalid classification process environment")
		}
	}
	return nil
}

func managedIdentity(root *os.Root, instanceID string) (processRecordData, error) {
	var record processRecordData
	body, info, err := readProcessFile(root, processRecord)
	if errors.Is(err, os.ErrNotExist) {
		return record, checkUntrackedPID(root)
	}
	if err != nil || json.Unmarshal(body, &record) != nil || record.InstanceID != instanceID || !validPID(record.PID) {
		return processRecordData{}, errors.New("invalid managed process record")
	}
	started, err := process.StartTime(record.PID)
	if errors.Is(err, os.ErrProcessDone) {
		return processRecordData{}, nil
	}
	if err != nil {
		return processRecordData{}, errors.New("could not check managed process identity")
	}
	if record.StartedAt.IsZero() {
		// Java records have no creation timestamp. The matching PID file and
		// the record's write time provide evidence of the original launch.
		if started.After(info.ModTime()) {
			return processRecordData{}, nil
		}
		pid, err := readPID(root)
		if err != nil || pid != record.PID || info.ModTime().Sub(started) > 5*time.Second {
			return processRecordData{}, errors.New("could not verify Java managed process record")
		}
		record.StartedAt = started.UTC()
		if err := saveProcessRecord(root, record); err != nil {
			return processRecordData{}, err
		}
	}
	if !record.StartedAt.Equal(started) {
		return processRecordData{}, nil
	}
	return record, nil
}

func checkUntrackedPID(root *os.Root) error {
	pid, err := readPID(root)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err == nil {
		if _, err := process.StartTime(pid); errors.Is(err, os.ErrProcessDone) {
			return nil
		}
	}
	return errors.New("managed process PID has no verifiable record")
}

func readPID(root *os.Root) (int, error) {
	body, _, err := readProcessFile(root, processPID)
	if err != nil {
		return 0, err
	}
	pid, err := strconv.Atoi(strings.TrimSpace(string(body)))
	if err != nil || !validPID(pid) {
		return 0, errors.New("invalid managed process PID")
	}
	return pid, nil
}

func validPID(pid int) bool {
	return pid > 1 && pid <= 1<<31-1 && pid != os.Getpid() && pid != os.Getppid()
}

func readProcessFile(root *os.Root, name string) ([]byte, os.FileInfo, error) {
	const maxRecordSize = 64 << 10
	info, err := root.Lstat(name)
	if err != nil {
		return nil, nil, err
	}
	if !info.Mode().IsRegular() || info.Size() > maxRecordSize {
		return nil, nil, errors.New("invalid managed process file")
	}
	file, err := root.Open(name)
	if err != nil {
		return nil, nil, err
	}
	defer file.Close()
	opened, err := file.Stat()
	if err != nil || !os.SameFile(info, opened) {
		return nil, nil, errors.New("managed process file changed during lookup")
	}
	body, err := io.ReadAll(io.LimitReader(file, maxRecordSize+1))
	if len(body) > maxRecordSize {
		return nil, nil, errors.New("managed process file exceeds size limit")
	}
	return body, opened, err
}

func runningProcess(record processRecordData) ProcessResult {
	return ProcessResult{Status: "RUNNING", PID: record.PID, Detail: record.Command}
}

func stopProcess(ctx context.Context, root *os.Root, active processRecordData) error {
	if active.PID != 0 {
		job, cancel := context.WithTimeout(ctx, 10*time.Second)
		defer cancel()
		if err := process.StopManaged(job, active.PID, active.StartedAt); err != nil {
			return fmt.Errorf("could not stop managed process tree: %w", err)
		}
	}
	return removeProcessFiles(root)
}

func removeProcessFiles(root *os.Root) error {
	for _, name := range []string{processPID, processRecord} {
		if err := root.Remove(name); err != nil && !errors.Is(err, os.ErrNotExist) {
			return errors.New("could not remove managed process record")
		}
	}
	return nil
}

func startProcess(ctx context.Context, classify, instance *os.Root, req ProcessRequest, active processRecordData) (ProcessResult, error) {
	packages, err := openExistingDirectory(classify, "packages")
	if err != nil {
		return ProcessResult{}, err
	}
	defer packages.Close()
	workdir, err := openExistingDirectory(packages, filepath.Base(filepath.FromSlash(req.Workdir)))
	if err != nil {
		return ProcessResult{}, err
	}
	defer workdir.Close()
	logs, err := openDirectory(classify, "logs")
	if err != nil {
		return ProcessResult{}, err
	}
	defer logs.Close()
	logFile, err := openProcessLog(logs, filepath.Base(filepath.FromSlash(req.LogFile)))
	if err != nil {
		return ProcessResult{}, err
	}
	defer logFile.Close()
	cmd := exec.Command(req.Argv[0], req.Argv[1:]...)
	if cmd.Err != nil {
		return ProcessResult{}, errors.New("managed process executable is unavailable")
	}
	cmd.Dir = workdir.Name()
	cmd.Stdout, cmd.Stderr = logFile, logFile
	cmd.Env = slices.DeleteFunc(cmd.Environ(), func(entry string) bool {
		key, _, _ := strings.Cut(entry, "=")
		return strings.EqualFold(key, nodeTokenEnv)
	})
	for key, value := range req.Env {
		cmd.Env = append(cmd.Env, key+"="+value)
	}
	if err := ctx.Err(); err != nil {
		return ProcessResult{}, err
	}
	if err := stopProcess(ctx, instance, active); err != nil {
		return ProcessResult{}, err
	}
	process.DetachManaged(cmd)
	if err := cmd.Start(); err != nil {
		return ProcessResult{}, errors.New("could not start managed process")
	}
	pid := cmd.Process.Pid
	done := make(chan error, 1)
	go func() { done <- cmd.Wait() }()
	started, err := process.StartTime(pid)
	if err != nil {
		_ = cmd.Process.Kill()
		return ProcessResult{}, errors.New("managed process exited or could not be identified during startup")
	}
	record := processRecordData{InstanceID: req.InstanceID, PID: pid, Command: req.Command, StartedAt: started.UTC()}
	if err := saveProcessRecord(instance, record); err != nil {
		return ProcessResult{}, errors.Join(err, stopProcess(context.WithoutCancel(ctx), instance, record))
	}
	if err := writeProcessFile(instance, processPID, []byte(strconv.Itoa(pid))); err != nil {
		return ProcessResult{}, errors.Join(err, stopProcess(context.WithoutCancel(ctx), instance, record))
	}
	observe := time.NewTimer(800 * time.Millisecond)
	defer observe.Stop()
	select {
	case <-done:
		return ProcessResult{}, errors.Join(fmt.Errorf("managed process exited during startup (exit=%d)", cmd.ProcessState.ExitCode()),
			removeProcessFiles(instance))
	case <-observe.C:
	case <-ctx.Done():
		// The record is durable. Once accepted, the service survives runner shutdown.
	}
	return runningProcess(record), nil
}

func saveProcessRecord(root *os.Root, record processRecordData) error {
	body, err := json.Marshal(record)
	if err != nil || len(body) > 64<<10 {
		return errors.New("invalid managed process record")
	}
	return writeProcessFile(root, processRecord, body)
}

func writeProcessFile(root *os.Root, name string, body []byte) error {
	tmp := ".record-" + rand.Text()
	f, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return errors.New("could not stage managed process record")
	}
	defer root.Remove(tmp)
	_, err = f.Write(body)
	if err := errors.Join(err, f.Close()); err != nil {
		return errors.New("could not write managed process record")
	}
	if err := root.Rename(tmp, name); err != nil {
		return errors.New("could not publish managed process record")
	}
	return nil
}

func openProcessLog(root *os.Root, name string) (*os.File, error) {
	info, err := root.Lstat(name)
	if errors.Is(err, os.ErrNotExist) {
		return root.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY|os.O_APPEND, 0600)
	}
	if err != nil || !info.Mode().IsRegular() {
		return nil, errors.New("invalid managed process log")
	}
	log, err := root.OpenFile(name, os.O_WRONLY|os.O_APPEND, 0)
	if err != nil {
		return nil, errors.New("could not append to managed process log")
	}
	opened, err := log.Stat()
	if err != nil || !os.SameFile(info, opened) {
		log.Close()
		return nil, errors.New("managed process log changed during lookup")
	}
	return log, nil
}
