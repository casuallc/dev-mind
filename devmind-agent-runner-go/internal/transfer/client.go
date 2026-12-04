package transfer

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/tls"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"time"
)

type Manifest struct {
	TotalBytes int64  `json:"totalBytes"`
	SHA256     string `json:"sha256"`
}

type Client struct {
	endpoint url.URL
	token    string
	http     *http.Client
}

func New(endpoint *url.URL, token string, tlsConfig *tls.Config) *Client {
	scheme := "http"
	if endpoint.Scheme == "wss" {
		scheme = "https"
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.TLSClientConfig = tlsConfig
	return &Client{
		endpoint: url.URL{Scheme: scheme, Host: endpoint.Host},
		token:    token,
		http: &http.Client{
			Transport: transport,
			Timeout:   60 * time.Second,
			CheckRedirect: func(*http.Request, []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
	}
}

func (c *Client) CloseIdleConnections() {
	c.http.CloseIdleConnections()
}

// DownloadVerified fetches a bundle from a caller-selected DevMind API path.
func (c *Client) DownloadVerified(ctx context.Context, path string, manifest Manifest, limit int64) ([]byte, error) {
	digest, err := hex.DecodeString(manifest.SHA256)
	if err != nil || len(digest) != sha256.Size || manifest.TotalBytes <= 0 {
		return nil, errors.New("invalid bundle manifest")
	}
	if manifest.TotalBytes > limit {
		return nil, fmt.Errorf("bundle exceeds %d MiB", limit>>20)
	}
	endpoint := c.endpoint
	endpoint.Path = path
	endpoint.RawQuery = url.Values{"token": {c.token}}.Encode()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint.String(), nil)
	if err != nil {
		return nil, errors.New("invalid bundle request")
	}
	resp, err := c.http.Do(req)
	if err != nil {
		// Request errors can include the node token in the URL.
		return nil, errors.New("bundle download failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("bundle download returned HTTP %d", resp.StatusCode)
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, manifest.TotalBytes+1))
	if err != nil || int64(len(body)) != manifest.TotalBytes {
		return nil, errors.New("bundle size mismatch or incomplete download")
	}
	actual := sha256.Sum256(body)
	if !bytes.Equal(actual[:], digest) {
		return nil, errors.New("bundle checksum mismatch")
	}
	return body, nil
}
