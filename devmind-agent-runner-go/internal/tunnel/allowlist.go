package tunnel

import (
	"net/netip"
	"strings"
)

type allowlist struct {
	exact    map[string]struct{}
	suffixes []string
}

func newAllowlist(patterns []string) allowlist {
	list := allowlist{exact: make(map[string]struct{}, len(patterns))}
	for _, pattern := range patterns {
		pattern = strings.TrimSpace(pattern)
		suffix, wildcard := strings.CutPrefix(pattern, "*.")
		host := normalizeHost(suffix)
		if host == "" {
			continue
		}
		if wildcard {
			list.suffixes = append(list.suffixes, host)
		} else {
			list.exact[host] = struct{}{}
		}
	}
	return list
}

// permits checks the exact value that will be dialed. Canonicalizing an OPEN
// host must never reinterpret a colon-bearing value as an allowed DNS name.
func (a allowlist) permits(target string) bool {
	host := normalizeHost(target)
	if host == "" {
		return false
	}
	if _, ok := a.exact[host]; ok {
		return true
	}
	for _, suffix := range a.suffixes {
		if host == suffix || strings.HasSuffix(host, "."+suffix) {
			return true
		}
	}
	return false
}

func normalizeHost(host string) string {
	// IPv6 literal with optional port: "[addr]:port" or "[addr]"
	if strings.HasPrefix(host, "[") {
		bracket := strings.Index(host, "]")
		if bracket == -1 {
			return ""
		}
		addr := host[1:bracket]
		// Anything after the closing bracket must be a ":digits" port.
		if bracket+1 < len(host) && host[bracket+1] != ':' {
			return ""
		}
		if bracket+2 < len(host) {
			port := host[bracket+2:]
			if strings.TrimFunc(port, func(r rune) bool { return r >= '0' && r <= '9' }) != "" {
				return ""
			}
		}
		if ip, err := netip.ParseAddr(addr); err == nil {
			return ip.String()
		}
		return ""
	}
	// Hostname or IPv4 with optional port. Unbracketed IPv6 is not a valid URI host,
	// so more than one colon is treated as an address literal first.
	if strings.Count(host, ":") > 1 {
		if ip, err := netip.ParseAddr(host); err == nil {
			return ip.String()
		}
		return ""
	}
	if idx := strings.LastIndex(host, ":"); idx != -1 {
		port := host[idx+1:]
		if port != "" && strings.TrimFunc(port, func(r rune) bool { return r >= '0' && r <= '9' }) == "" {
			host = host[:idx]
		}
	}
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.String()
	}
	host = strings.ToLower(strings.TrimRight(host, "."))
	for _, char := range host {
		if !strings.ContainsRune("abcdefghijklmnopqrstuvwxyz0123456789-_.", char) {
			return ""
		}
	}
	return host
}
