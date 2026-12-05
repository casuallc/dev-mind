package execjob

import (
	"archive/zip"
	"bytes"
	"context"
	"os"
	"testing"
)

func TestLabBundleRejectsCorruptionAndAmbiguousNames(t *testing.T) {
	for _, fixture := range []struct {
		name string
		add  string
	}{
		{name: "invalid CRC"},
		{name: "case collision", add: "ENTRY.py"},
		{name: "path separator", add: `folder\escape.py`},
	} {
		t.Run(fixture.name, func(t *testing.T) {
			var body bytes.Buffer
			archive := zip.NewWriter(&body)
			write := func(name, data string) {
				t.Helper()
				entry, err := archive.CreateHeader(&zip.FileHeader{Name: name, Method: zip.Store})
				if err != nil {
					t.Fatal(err)
				}
				if _, err := entry.Write([]byte(data)); err != nil {
					t.Fatal(err)
				}
			}
			write("bundle.json", `{"entry":"entry.py","payloadName":"data.json"}`)
			write("entry.py", "test-script-CRC")
			write("data.json", "{}")
			if fixture.add != "" {
				write(fixture.add, "unexpected")
			}
			if err := archive.Close(); err != nil {
				t.Fatal(err)
			}
			if fixture.add == "" {
				at := bytes.Index(body.Bytes(), []byte("test-script-CRC"))
				if at < 0 {
					t.Fatal("fixture contents were not stored")
				}
				body.Bytes()[at] ^= 1
			}
			root, err := os.OpenRoot(t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			defer root.Close()
			if _, err := extractLabBundle(context.Background(), root, body.Bytes()); err == nil {
				t.Fatal("invalid archive was accepted")
			}
		})
	}
}
