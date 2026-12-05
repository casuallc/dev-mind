package runner

import (
	"context"
	"log"
	"time"
)

func (r *runner) sweepBuildWorkspaces(ctx context.Context) {
	defer r.children.Done()
	timer := time.NewTimer(r.gcInitialDelay)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		removed, err := r.workspaces.SweepBuilds(ctx, r.buildRetention)
		if ctx.Err() != nil {
			return
		}
		if removed != 0 || err != nil {
			log.Printf("build workspace retention: removed=%d, incomplete=%t", removed, err != nil)
		}
		timer.Reset(r.gcInterval)
	}
}
