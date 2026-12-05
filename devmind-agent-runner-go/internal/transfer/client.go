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
	var body bytes.Buffer
	_, err := c.download(ctx, path, limit, timeout, &body, nil)
	if err != nil {
		return nil, err
	}
	return body.Bytes(), nil
}

// DownloadWithChecksum streams a bundle into temporary storage and checks the
// digest supplied by the DevMind endpoint before the caller uses the bytes.
func (c *Client) DownloadWithChecksum(ctx context.Context, path string, limit int64, timeout time.Duration, target io.Writer) (int64, error) {
	hash := sha256.New()
	var expected []byte
	size, err := c.download(ctx, path, limit, timeout, io.MultiWriter(target, hash), func(header http.Header) error {
		var err error
		expected, err = hex.DecodeString(header.Get("X-Content-Sha256"))
		if err != nil || len(expected) != sha256.Size {
			return errors.New("bundle response has no valid SHA-256 digest")
		}
		return nil
	})
	if err != nil {
		return 0, err
	}
	if size == 0 || !bytes.Equal(expected, hash.Sum(nil)) {
		return 0, errors.New("bundle checksum mismatch or empty bundle")
	}
	return size, nil
}

func (c *Client) download(ctx context.Context, path string, limit int64, timeout time.Duration, target io.Writer, checkHeaders func(http.Header) error) (int64, error) {
	ctx, cancel := context.WithTimeout(ctx, timeout)
	defer cancel()
	req, err := c.request(ctx, http.MethodGet, path, nil, nil)
	if err != nil {
		return 0, errors.New("invalid bundle request")
	}
	resp, err := c.http.Do(req)
	if err != nil {
		// Request errors can include the node token in the URL.
		return 0, errors.New("bundle download failed")
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("bundle download returned HTTP %d", resp.StatusCode)
	}
	if resp.ContentLength > limit {
		return 0, errors.New("bundle exceeds download limit")
	}
	if checkHeaders != nil {
		if err := checkHeaders(resp.Header); err != nil {
			return 0, err
		}
	}
	size, err := io.Copy(target, io.LimitReader(resp.Body, limit+1))
	if err != nil {
		return 0, errors.New("incomplete bundle download")
	}
	if size > limit {
		return 0, errors.New("bundle exceeds download limit")
	}
	return size, nil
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
