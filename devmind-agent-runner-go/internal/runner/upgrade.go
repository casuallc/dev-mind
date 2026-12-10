package runner

import (
	"context"
	"fmt"
	"log"
	"time"

	"devmind-agent-runner-go/internal/control"
	"devmind-agent-runner-go/internal/protocol"
	"devmind-agent-runner-go/internal/upgrade"
)

const forceUpgradeDrainTimeout = 60 * time.Second

// startUpgrade is called with r.mu held. It never performs network I/O inline:
// the control read loop must remain available for heartbeats and session exits.
func (r *runner) startUpgrade(ctx context.Context, link *control.Link, request *protocol.Upgrade) {
	if request == nil {
		r.sendUpgradeAck(link, false, "invalid upgrade payload", 0)
		return
	}
	if r.upgradeRunning {
		r.sendUpgradeAck(link, false, "upgrade already in progress", len(r.sessions))
		return
	}
	if len(r.sessions) != 0 && !request.Force {
		r.sendUpgradeAck(link, false, "busy", len(r.sessions))
		return
	}
	r.upgradeRunning = true
	if request.Force {
		for _, session := range r.sessions {
			session.cancel()
		}
	}
	r.children.Add(1)
	go func() {
		defer r.children.Done()
		r.performUpgrade(ctx, link, request)
	}()
}

func (r *runner) performUpgrade(ctx context.Context, link *control.Link, request *protocol.Upgrade) {
	fail := func(err error) {
		r.mu.Lock()
		r.upgradeRunning = false
		active := len(r.sessions)
		r.mu.Unlock()
		message := protocol.RedactToken(err.Error(), r.token)
		if len(message) > 1000 {
			message = message[:1000]
		}
		log.Printf("upgrade to %s not started: %s", request.Version, message)
		r.sendUpgradeAck(link, false, message, active)
	}
	if request.Force {
		if err := r.drainSessions(ctx); err != nil {
			fail(err)
			return
		}
	}
	if r.identity.mode != "process" && r.identity.name == "" {
		fail(fmt.Errorf("managed service upgrade requires DEVMIND_RUNNER_SERVICE_NAME"))
		return
	}
	client := &upgrade.Client{Endpoint: r.endpoint, TLSConfig: r.tlsConfig, Token: r.token,
		Executable: r.executable, Args: r.args, ServiceMode: r.identity.mode, ServiceName: r.identity.name}
	stageCtx, cancel := context.WithTimeout(ctx, 5*time.Minute)
	defer cancel()
	staged, err := client.Stage(stageCtx, upgrade.Request{Version: request.Version, SHA256: request.SHA256,
		SizeBytes: request.SizeBytes, Force: request.Force, RunnerKind: request.RunnerKind,
		TargetOS: request.TargetOS, TargetArch: request.TargetArch})
	if err != nil {
		fail(err)
		return
	}
	if err := staged.Start(); err != nil {
		fail(err)
		return
	}
	log.Printf("upgrade helper for %s started; runner will exit after its acknowledgement", request.Version)
	ackCtx, ackCancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer ackCancel()
	if !link.SendSync(ackCtx, frame{"type": "upgrade_ack", "ok": true, "activeSessions": 0}) {
		log.Print("upgrade acknowledgement could not be written; helper will continue after this process exits")
	}
	r.runCancel()
}

func (r *runner) drainSessions(ctx context.Context) error {
	deadline := time.NewTimer(forceUpgradeDrainTimeout)
	defer deadline.Stop()
	ticker := time.NewTicker(100 * time.Millisecond)
	defer ticker.Stop()
	for {
		r.mu.Lock()
		active := len(r.sessions)
		r.mu.Unlock()
		if active == 0 {
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-deadline.C:
			return fmt.Errorf("force upgrade timed out with %d active sessions", active)
		case <-ticker.C:
		}
	}
}

func (r *runner) sendUpgradeAck(link *control.Link, ok bool, reason string, active int) {
	ack := frame{"type": "upgrade_ack", "ok": ok, "activeSessions": active}
	if reason != "" {
		ack["reason"] = reason
	}
	link.Send(ack)
}
