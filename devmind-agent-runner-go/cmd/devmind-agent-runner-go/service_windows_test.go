package main

import (
	"context"
	"testing"
	"time"

	"golang.org/x/sys/windows/svc"
)

func TestWindowsServiceStopCancelsRunner(t *testing.T) {
	service := &windowsService{run: func(ctx context.Context) error {
		<-ctx.Done()
		return nil
	}}
	requests := make(chan svc.ChangeRequest, 1)
	status := make(chan svc.Status, 2)
	exit := make(chan uint32, 1)
	go func() {
		_, code := service.Execute(nil, requests, status)
		exit <- code
	}()
	waitState := func(want svc.State) {
		t.Helper()
		select {
		case got := <-status:
			if got.State != want {
				t.Fatalf("wanted service state %v, got %v", want, got.State)
			}
		case <-time.After(5 * time.Second):
			t.Fatalf("service state %v timed out", want)
		}
	}
	waitState(svc.Running)
	requests <- svc.ChangeRequest{Cmd: svc.Stop}
	waitState(svc.StopPending)
	select {
	case code := <-exit:
		if code != 0 {
			t.Fatalf("got exit code %d", code)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("runner did not exit after SCM stop")
	}
}
