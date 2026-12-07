package transfer

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"time"
)

const FileTransferLimit = 100 << 20

var fileTransferID = regexp.MustCompile(`^[[:xdigit:]]{8}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{4}-[[:xdigit:]]{12}$`)

func fileTransferPath(id string) (string, error) {
	if !fileTransferID.MatchString(id) {
		return "", errors.New("invalid node file transfer identifier")
	}
	return "/api/agent/files-transfer/" + id, nil
}

// PullFile receives and verifies the exact bytes staged by the service.
func (c *Client) PullFile(ctx context.Context, id string, manifest Manifest, target io.Writer) error {
	path, err := fileTransferPath(id)
	if err != nil {
		return err
	}
	return c.downloadVerifiedTo(ctx, path, manifest, FileTransferLimit, 270*time.Second, target)
}

// PushFile streams a bounded node file to the service's download relay.
func (c *Client) PushFile(ctx context.Context, id string, size int64, sha string, source io.Reader) error {
	path, err := fileTransferPath(id)
	if err != nil {
		return err
	}
	if size < 0 || size > FileTransferLimit {
		return errors.New("invalid node file transfer size")
	}
	ctx, cancel := context.WithTimeout(ctx, 270*time.Second)
	defer cancel()
	body := io.Reader(http.NoBody)
	if size > 0 {
		body = io.LimitReader(source, size)
	}
	req, err := c.request(ctx, http.MethodPost, path, nil, body)
	if err != nil {
		return errors.New("could not create node file push request")
	}
	req.ContentLength = size
	req.Header.Set("Content-Type", "application/octet-stream")
	req.Header.Set("X-SHA256", sha)
	resp, err := c.http.Do(req)
	if err != nil {
		return errors.New("node file push request failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("node file push returned HTTP %d", resp.StatusCode)
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 8<<10))
	return nil
}
