package runner

import (
	"context"
	"encoding/json"
	"errors"
	"os"

	"devmind-agent-runner-go/internal/sessionio"
	"devmind-agent-runner-go/internal/transfer"
)

const contextLimit = 64 << 20

func (r *runner) prepareContext(ctx context.Context, shared, code *os.Root, id string, raw json.RawMessage) error {
	var manifest transfer.Manifest
	if err := json.Unmarshal(raw, &manifest); err != nil {
		return errors.New("invalid context manifest")
	}
	body, err := r.transfers.DownloadVerified(ctx, "/api/agent/context/"+id, manifest, contextLimit)
	if err != nil {
		return err
	}
	return sessionio.MaterializeContext(shared, code, body)
}
