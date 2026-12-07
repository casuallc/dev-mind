package tunnel

import "testing"

func TestAllowlist(t *testing.T) {
	tests := []struct {
		name     string
		patterns []string
		target   string
		want     bool
	}{
		{"exact match", []string{"example.com"}, "example.com", true},
		{"exact mismatch", []string{"example.com"}, "other.com", false},
		{"wildcard suffix", []string{"*.example.com"}, "sub.example.com", true},
		{"wildcard not parent", []string{"*.example.com"}, "example.com", true},
		{"wildcard too deep", []string{"*.example.com"}, "a.b.example.com", true},
		{"wildcard mismatch", []string{"*.example.com"}, "other.com", false},
		{"case insensitive", []string{"EXAMPLE.COM"}, "example.com", true},
		{"ipv4 exact", []string{"192.168.1.1"}, "192.168.1.1", true},
		{"ipv4 mismatch", []string{"192.168.1.1"}, "192.168.1.2", false},
		{"ipv6 exact", []string{"::1"}, "::1", true},
		{"ipv6 bracket target", []string{"::1"}, "[::1]", true},
		{"port stripped from pattern", []string{"example.com:443"}, "example.com:80", true},
		{"port stripped from target", []string{"example.com"}, "example.com:443", true},
		{"ipv6 with port", []string{"[::1]:443"}, "[::1]:80", true},
		{"multiple patterns", []string{"example.com", "*.corp.local"}, "api.corp.local", true},
		{"empty pattern skipped", []string{"", "example.com"}, "example.com", true},
		{"invalid target rejected", []string{"example.com"}, "exa mple.com", false},
		{"empty target rejected", []string{"example.com"}, "", false},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			list := newAllowlist(tt.patterns)
			if got := list.permits(tt.target); got != tt.want {
				t.Fatalf("permits(%q) = %v, want %v", tt.target, got, tt.want)
			}
		})
	}
}
