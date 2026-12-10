package runner

import (
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"sync"
)

// terminalBindingStore mirrors the Java runner's terminal-bindings.json:
// term-/req-/sid- pseudo-session key → absolute aggregate workspace root
// (CAP-115). The map is rewritten whole via a temporary file and rename;
// concurrent terminal workspaces are few, so whole-map persistence is the
// simplest reliable scheme. Entries whose directory vanished are skipped on
// load; a released workspace removes its binding explicitly.
type terminalBindingStore struct {
	path  string
	mu    sync.Mutex
	bound map[string]string
}

func openTerminalBindingStore(workspaceRoot string) *terminalBindingStore {
	store := &terminalBindingStore{
		path:  filepath.Join(workspaceRoot, "terminal-bindings.json"),
		bound: make(map[string]string),
	}
	data, err := os.ReadFile(store.path)
	if err != nil {
		return store
	}
	var entries map[string]string
	if err := json.Unmarshal(data, &entries); err != nil {
		log.Printf("terminal workspace bindings unreadable, starting empty: %v", err)
		return store
	}
	for key, dir := range entries {
		if info, err := os.Stat(dir); err == nil && info.IsDir() {
			store.bound[key] = dir
		}
	}
	return store
}

func (s *terminalBindingStore) get(key string) (string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	dir, ok := s.bound[key]
	return dir, ok
}

func (s *terminalBindingStore) set(key, dir string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.bound[key] = dir
	s.persistLocked()
}

func (s *terminalBindingStore) remove(key string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, ok := s.bound[key]; ok {
		delete(s.bound, key)
		s.persistLocked()
	}
}

func (s *terminalBindingStore) entries() map[string]string {
	s.mu.Lock()
	defer s.mu.Unlock()
	snapshot := make(map[string]string, len(s.bound))
	for key, dir := range s.bound {
		snapshot[key] = dir
	}
	return snapshot
}

func (s *terminalBindingStore) persistLocked() {
	data, err := json.MarshalIndent(s.bound, "", "  ")
	if err != nil {
		return
	}
	tmp := s.path + ".tmp"
	if err := os.WriteFile(tmp, data, 0600); err != nil {
		log.Printf("terminal workspace bindings not persisted: %v", err)
		return
	}
	if err := os.Rename(tmp, s.path); err != nil {
		log.Printf("terminal workspace bindings not published: %v", err)
	}
}
