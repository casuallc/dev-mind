package main

import (
	"context"
	"time"

	"golang.org/x/sys/windows/svc"
)

func runService(name string, run func(context.Context) error) error {
	service := &windowsService{run: run}
	if err := svc.Run(name, service); err != nil {
		return err
	}
	return service.err
}

type windowsService struct {
	run func(context.Context) error
	err error
}

func (s *windowsService) Execute(_ []string, requests <-chan svc.ChangeRequest, status chan<- svc.Status) (bool, uint32) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	done := make(chan error, 1)
	go func() { done <- s.run(ctx) }()
	state := svc.Status{State: svc.Running, Accepts: svc.AcceptStop | svc.AcceptShutdown}
	status <- state
	var timer *time.Ticker
	var tick <-chan time.Time
	for {
		select {
		case err := <-done:
			if err != nil {
				s.err = err
				return true, 1
			}
			return false, 0
		case request := <-requests:
			switch request.Cmd {
			case svc.Interrogate:
				status <- state
			case svc.Stop, svc.Shutdown:
				if state.State != svc.StopPending {
					state = svc.Status{State: svc.StopPending, CheckPoint: 1, WaitHint: 5000}
					status <- state
					timer = time.NewTicker(2 * time.Second)
					defer timer.Stop()
					tick = timer.C
					cancel()
				}
			}
		case <-tick:
			state.CheckPoint++
			status <- state
		}
	}
}
