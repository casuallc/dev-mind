package execjob

import "testing"

func TestProgramVersionConstraints(t *testing.T) {
	for _, tc := range []struct {
		actual, constraint string
		want               bool
	}{
		{"21.0.2", "", true},
		{"21.0.2", ">= 17", true},
		{"21.0.2", ">21.0.2", false},
		{"21.0.2", "21", false},
		{"21.0.0", "21", true},
		{"21.0.2+13", "21.0.2", true},
		{"20.0.9", ">=21", false},
	} {
		if got := satisfiesProgramVersion(tc.actual, tc.constraint); got != tc.want {
			t.Errorf("satisfiesProgramVersion(%q, %q) = %t, want %t", tc.actual, tc.constraint, got, tc.want)
		}
	}
}
