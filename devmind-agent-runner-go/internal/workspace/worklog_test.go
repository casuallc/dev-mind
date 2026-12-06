package workspace

import "testing"

func TestWorklogWorkspaceLeasesOneSessionPerOwner(t *testing.T) {
	manager, err := Open(t.TempDir(), nil)
	if err != nil {
		t.Fatal(err)
	}
	defer manager.Close()
	root := t.TempDir()
	first, err := manager.OpenWorklog(root, "alice")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := manager.OpenWorklog(root, "alice"); err == nil {
		t.Fatal("concurrent session acquired the same worklog directory")
	}
	other, err := manager.OpenWorklog(root, "bob")
	if err != nil {
		t.Fatal(err)
	}
	defer other.Close()
	if err := first.Close(); err != nil {
		t.Fatal(err)
	}
	reopened, err := manager.OpenWorklog(root, "alice")
	if err != nil {
		t.Fatal(err)
	}
	defer reopened.Close()
}
