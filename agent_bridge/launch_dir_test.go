package main

import (
	"os"
	"path/filepath"
	"testing"
)

func TestAgentLaunchDir(t *testing.T) {
	base, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	root, home := filepath.Join(base, "root"), filepath.Join(base, "alias")
	rel := filepath.Join("conf", "online", "42")
	dir := filepath.Join(root, rel)
	if err := os.MkdirAll(dir, 0700); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(root, home); err != nil {
		t.Fatal(err)
	}
	if err := os.Symlink(dir, filepath.Join(root, "conf", "online", "43")); err != nil {
		t.Fatal(err)
	}
	for _, d := range []string{dir, filepath.Join(home, rel), dir + "/.", dir + "0", filepath.Join(root, "conf", "online", "43"), root, base} {
		want := d
		if d == dir {
			want = filepath.Join(home, rel)
		}
		if got := agentLaunchDir(home, d); got != want {
			t.Errorf("dir %q got %q want %q", d, got, want)
		}
	}
}
