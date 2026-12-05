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
	body, err := c.DownloadBounded(ctx, path, manifest.TotalBytes, 60*time.Second)
	if err != nil {
		return nil, err
	}
	if int64(len(body)) != manifest.TotalBytes {
		return nil, errors.New("bundle size mismatch or incomplete download")
	}
	actual := sha256.Sum256(body)
	if !bytes.Equal(actual[:], digest) {
		return nil, errors.New("bundle checksum mismatch")
	}
	return body, nil
}

// DownloadBounded retrieves an authenticated DevMind payload of unknown size.
func (c *Client) DownloadBounded(ctx context.Context, path string, limit int64, timeout time.Duration) ([]byte, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := c.request(ctx, http.MethodGet, path, nil, nil)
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
	if resp.ContentLength > limit {
		return nil, errors.New("bundle exceeds download limit")
	}
	body, err := io.ReadAll(io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return nil, errors.New("incomplete bundle download")
	}
	if int64(len(body)) > limit {
		return nil, errors.New("bundle exceeds download limit")
	}
	return body, nil
}

func (c *Client) request(ctx context.Context, method, path string, query url.Values, body io.Reader) (*http.Request, error) {
	endpoint := c.endpoint
	endpoint.Path = path
	params := url.Values{"token": {c.token}}
	for key, values := range query {
		if key != "token" {
			params[key] = values
		}
	}
	endpoint.RawQuery = params.Encode()
	return http.NewRequestWithContext(ctx, method, endpoint.String(), body)
}
