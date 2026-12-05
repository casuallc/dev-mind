package transfer

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"
)

type TextOutput struct {
	Name    string `json:"name"`
	Content string `json:"content"`
}

func (c *Client) UploadTextOutputs(ctx context.Context, id string, items []TextOutput) error {
	payload, err := json.Marshal(struct {
		Files []TextOutput `json:"files"`
	}{Files: items})
	if err != nil {
		return errors.New("could not encode text outputs")
	}
	ctx, cancel := context.WithTimeout(ctx, 60*time.Second)
	defer cancel()
	return c.postOutput(ctx, "/api/agent/output/"+id, nil, "application/json", payload)
}

func (c *Client) UploadOutputAttachment(ctx context.Context, id, name, mime string, data []byte) error {
	query := url.Values{"name": {name}}
	if mime != "" && len(mime) <= 128 {
		query.Set("contentType", mime)
	}
	ctx, cancel := context.WithTimeout(ctx, 180*time.Second)
	defer cancel()
	return c.postOutput(ctx, "/api/agent/output/"+id+"/attachment", query, "application/octet-stream", data)
}

func (c *Client) postOutput(ctx context.Context, path string, query url.Values, contentType string, data []byte) error {
	req, err := c.request(ctx, http.MethodPost, path, query, bytes.NewReader(data))
	if err != nil {
		return errors.New("could not create output upload request")
	}
	req.Header.Set("Content-Type", contentType)
	resp, err := c.http.Do(req)
	if err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		// Transport errors may contain the node token in the request URL.
		return errors.New("output upload request failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("output upload returned HTTP %d", resp.StatusCode)
	}
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 8<<10))
	return nil
}
