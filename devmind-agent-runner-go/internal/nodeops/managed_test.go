package nodeops

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"devmind-agent-runner-go/internal/process"
)

func TestManagedProcessFixture(t *testing.T) {
	switch os.Getenv("NODEOPS_FIXTURE_MODE") {
	case "service":
		child := exec.Command(os.Args[0], "-test.run=^TestManagedProcessFixture$")
		child.Env = append(os.Environ(), "NODEOPS_FIXTURE_MODE=worker")
		if err := child.Start(); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile("worker.pid", []byte(strconv.Itoa(child.Process.Pid)), 0600); err != nil {
			t.Fatal(err)
		}
		fmt.Printf("fixture output %s token=%s\n", os.Getenv("NODEOPS_FIXTURE_MESSAGE"), os.Getenv(nodeTokenEnv))
		_ = child.Wait()
	case "worker":
		time.Sleep(2 * time.Minute)
	}
}

func TestManagedProcessLifecycleAndJavaRecord(t *testing.T) {
	t.Setenv(nodeTokenEnv, "fixture-node-token")
	ctx := context.Background()
	workspace := t.TempDir()
	install := filepath.Join(workspace, "classify", "packages", "pkg-1")
	if err := os.MkdirAll(install, 0700); err != nil {
		t.Fatal(err)
	}
	executable, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	req := ProcessRequest{
		Action: "start", InstanceID: "7", Command: "fixture command",
		Workdir: "packages/pkg-1", PIDFile: "run/inst-7/proc.pid", LogFile: "logs/inst-7.log",
		Argv: []string{executable, "-test.run=^TestManagedProcessFixture$"},
		Env:  map[string]string{"NODEOPS_FIXTURE_MODE": "service", "NODEOPS_FIXTURE_MESSAGE": "spaces and & literal"},
	}
	apply := func(action string) ProcessResult {
		t.Helper()
		command := req
		command.Action = action
		result, err := ManageProcess(ctx, workspace, command)
		if err != nil {
			t.Fatalf("%s: %v", action, err)
		}
		return result
	}
	t.Cleanup(func() { apply("stop") })
	if status := apply("status"); status.Status != "STOPPED" {
		t.Fatalf("initial status: %+v", status)
	}
	firstContext, cancel := context.WithCancel(ctx)
	first, err := ManageProcess(firstContext, workspace, req)
	cancel()
	if err != nil {
		t.Fatal(err)
	}
	if first.Status != "RUNNING" || first.PID <= 1 || apply("start").PID != first.PID {
		t.Fatalf("start is not idempotent: %+v", first)
	}
	workerText, err := os.ReadFile(filepath.Join(install, "worker.pid"))
	if err != nil {
		t.Fatal(err)
	}
	worker, err := strconv.Atoi(string(workerText))
	if err != nil {
		t.Fatal(err)
	}
	workerStarted, err := process.StartTime(worker)
	if err != nil {
		t.Fatal(err)
	}
	started, err := process.StartTime(first.PID)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(workspace, "classify", "run", "inst-7", processRecord)
	legacy := fmt.Sprintf(`{"instanceId":"7","pid":%d,"command":"fixture command"}`, first.PID)
	if err := os.WriteFile(path, []byte(legacy), 0600); err != nil {
		t.Fatal(err)
	}
	if err := os.Chtimes(path, started, started.Add(time.Second)); err != nil {
		t.Fatal(err)
	}
	if got := apply("status"); got != first {
		t.Fatalf("Java process record did not reconcile: got %+v want %+v", got, first)
	}
	data, err := os.ReadFile(path)
	var record processRecordData
	if err != nil || json.Unmarshal(data, &record) != nil || !record.StartedAt.Equal(started) {
		t.Fatalf("reconciled process identity was not stored: %v", err)
	}
	// A reused PID must not be treated as belonging to a stale record.
	stale := record
	stale.StartedAt = started.Add(-time.Hour)
	staleData, err := json.Marshal(stale)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, staleData, 0600); err != nil {
		t.Fatal(err)
	}
	status, statusErr := ManageProcess(ctx, workspace, ProcessRequest{Action: "status", InstanceID: req.InstanceID, PIDFile: req.PIDFile})
	if err := os.WriteFile(path, data, 0600); err != nil {
		t.Fatal(err)
	}
	if statusErr != nil || status.Status != "STOPPED" {
		t.Fatalf("stale PID was accepted: %+v, %v", status, statusErr)
	}
	second := apply("restart")
	if second.Status != "RUNNING" || second.PID == first.PID {
		t.Fatalf("restart did not replace the service: %+v", second)
	}
	deadline := time.Now().Add(5 * time.Second)
	for {
		actual, err := process.StartTime(worker)
		if errors.Is(err, os.ErrProcessDone) || (err == nil && !actual.Equal(workerStarted)) {
			break
		}
		if time.Now().After(deadline) {
			t.Fatalf("old service worker survived restart: %v", err)
		}
		time.Sleep(25 * time.Millisecond)
	}
	if got := apply("stop"); got.Status != "STOPPED" || apply("status").Status != "STOPPED" {
		t.Fatalf("stop did not clear service state: %+v", got)
	}
	logs, err := os.ReadFile(filepath.Join(workspace, "classify", "logs", "inst-7.log"))
	if err != nil || strings.Count(string(logs), "fixture output spaces and & literal token=\n") != 2 {
		t.Fatalf("service log was not appended or inherited the node token: %q, %v", logs, err)
	}
}
