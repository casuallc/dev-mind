package terminal

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// writeTestRoot 建一个带仓库形态（含 .git 目录）的临时工作区。
func writeTestRoot(t *testing.T) (string, *os.Root) {
	t.Helper()
	base := t.TempDir()
	root, err := os.OpenRoot(base)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { root.Close() })
	for _, dir := range []string{".git/info", "sub"} {
		if err := root.MkdirAll(dir, 0700); err != nil {
			t.Fatal(err)
		}
	}
	return base, root
}

func TestWriteProfileAllowsBuildToolsAndRedirects(t *testing.T) {
	base, root := writeTestRoot(t)
	script, err := Authorize(root, "", "echo hello > sub/out.txt && git status", WriteProfile())
	if err != nil {
		t.Fatalf("write profile rejected a valid command: %v", err)
	}
	if !strings.Contains(script, "> 'sub/out.txt'") {
		t.Fatalf("redirect was not reconstructed: %q", script)
	}
	// ./mvnw 这类显式相对包装器在写档放行
	if _, err := Authorize(root, "", "./mvnw -v", WriteProfile()); err != nil {
		t.Fatalf("./mvnw rejected: %v", err)
	}
	// 已存在文件也可重定向写入
	if err := os.WriteFile(filepath.Join(base, "exists.txt"), []byte("old"), 0600); err != nil {
		t.Fatal(err)
	}
	if _, err := Authorize(root, "", "echo new >> exists.txt", WriteProfile()); err != nil {
		t.Fatalf("append redirect rejected: %v", err)
	}
}

func TestWriteProfileRejectsUnsafeRedirects(t *testing.T) {
	_, root := writeTestRoot(t)
	for _, command := range []string{
		"echo x > ../escape.txt",       // 逃逸工作区
		"echo x > missing-dir/out.txt", // 父目录不存在
		"echo x > /abs/out.txt",        // 绝对路径
		"echo x > sub",                 // 目标是目录
		"echo x 2> sub/err.txt",        // 描述符重定向
		"echo x > a.txt > b.txt",       // 多个重定向
		"echo x > sub/out.txt extra",   // 目标必须是命令尾词
		"cd sub > out.txt",             // cd 禁带重定向
		"echo x > .git/info/exclude",   // info/exclude 硬块
	} {
		if script, err := Authorize(root, "", command, WriteProfile()); err == nil {
			t.Errorf("accepted %q as %q", command, script)
		}
	}
	// 重定向未开启时旧行为不变
	if _, err := Authorize(root, "", "echo x > sub/out.txt", Policy{Allow: writeCommands}); err == nil {
		t.Error("redirect accepted without Redirect permission")
	}
}

func TestWriteProfileHardBlocksSurviveCustomAllowlists(t *testing.T) {
	_, root := writeTestRoot(t)
	custom := Policy{Allow: []string{"rm", "cp", "mv", "tee", "sed", "cat"}, Redirect: true}
	for _, command := range []string{
		"rm -rf /", "rm -r ~", "rm --recursive $HOME", "rm -Rf ${HOME}", "rm -r ~/",
		"rm sub/info/exclude", "cp a sub/info/exclude", "mv a .git/info/exclude",
		"sed -i s/a/b/ .git/info/exclude", "sed -i.bak s/a/b/ x/info/exclude",
		"tee repo/info/exclude", "cat .git/info/exclude > out.txt",
	} {
		if script, err := Authorize(root, "", command, custom); err == nil {
			t.Errorf("hard block bypassed by %q as %q", command, script)
		}
	}
	// 只读访问 info/exclude 不拦（与 Java 一致）
	if _, err := Authorize(root, "", "cat .git/info/exclude", custom); err != nil {
		t.Fatalf("read of info/exclude blocked: %v", err)
	}
	// 普通递归删除不受影响
	if _, err := Authorize(root, "", "rm -rf sub", custom); err != nil {
		t.Fatalf("ordinary recursive delete blocked: %v", err)
	}
}
