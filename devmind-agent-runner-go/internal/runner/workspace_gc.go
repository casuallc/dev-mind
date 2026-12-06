package runner

import (
	"context"
	"log"
	"time"
)

func (r *runner) sweepWorkspaces(ctx context.Context) {
	defer r.children.Done()
	timer := time.NewTimer(r.gcInitialDelay)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		builds, buildErr := r.workspaces.SweepBuilds(ctx, r.buildRetention)
		sessions, sessionErr := r.workspaces.SweepSessions(ctx, r.sessionRetention)
		if ctx.Err() != nil {
			return
		}
		if builds != 0 || sessions != 0 || buildErr != nil || sessionErr != nil {
			log.Printf("workspace retention: builds=%d, sessions=%d, incomplete=%t", builds, sessions, buildErr != nil || sessionErr != nil)
		}
		timer.Reset(r.gcInterval)
	}
}
