package runner

import (
	"context"
	"maps"
	"time"
)

func (r *runner) refreshToolchain(ctx context.Context) {
	defer r.children.Done()
	for {
		snapshot := r.toolchainDetector.Detect(ctx)
		if ctx.Err() != nil {
			return
		}
		r.updateToolchain(snapshot)
		if r.toolchainRefresh <= 0 {
			return
		}
		timer := time.NewTimer(r.toolchainRefresh)
		select {
		case <-ctx.Done():
			timer.Stop()
			return
		case <-timer.C:
		}
	}
}

func (r *runner) updateToolchain(snapshot map[string]string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if !maps.Equal(snapshot, r.toolchainSnapshot) {
		r.toolchainSnapshot = snapshot
		r.toolchainDirty = true
	}
}

// appendToolchain is called with r.mu held. A reconnect always publishes the
// latest snapshot even if the previous transport dropped its last heartbeat.
func (r *runner) appendToolchain(message frame) {
	if len(r.toolchainSnapshot) != 0 {
		message["toolchain"] = r.toolchainSnapshot
	}
	r.toolchainDirty = false
}

func (r *runner) heartbeat() frame {
	r.mu.Lock()
	defer r.mu.Unlock()
	heartbeat := frame{"type": "heartbeat"}
	if r.toolchainDirty {
		r.appendToolchain(heartbeat)
	}
	r.appendWorkspaceUsage(heartbeat)
	return heartbeat
}
