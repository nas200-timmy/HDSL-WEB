// HDSL-web 单文件绿色版启动器。
//
// 这个 exe 自己就带着整个 app-image（`payload.zip`，解压后是 `HDSL/`）。
// 双击时：
//   - 旁边没有 `HDSL/`（或版本标记不匹配）→ 解压到 exe 所在目录；
//   - 已经装好且版本一致 → 直接启动，不再解压。
//
// 数据在 `HDSL/data/`，升级只覆盖程序文件，不碰数据。删 `HDSL/` 即卸载。
package main

import (
	"archive/zip"
	"bytes"
	_ "embed"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

//go:embed payload.zip
var payload []byte

// 构建时由 CI 注入（-X main.version / -X main.arch）。
var (
	version = "dev"
	arch    = "unknown"
)

func main() {
	exe, err := os.Executable()
	if err != nil {
		fail("无法定位自身: %v", err)
	}
	base := filepath.Dir(exe)
	inner := filepath.Join(base, "HDSL", "HDSL.exe")
	marker := filepath.Join(base, "HDSL", ".hdsl-payload")

	want := version + "-" + arch
	if !installed(marker, inner, want) {
		fmt.Printf("首次运行：正在把运行时解压到 %s ...\n", filepath.Join(base, "HDSL"))
		if err := extract(base); err != nil {
			fail("解压失败: %v", err)
		}
		if err := os.WriteFile(marker, []byte(want+"\n"), 0o644); err != nil {
			fail("写入版本标记失败: %v", err)
		}
	}

	cmd := exec.Command(inner)
	cmd.Dir = filepath.Join(base, "HDSL")
	cmd.Stdin, cmd.Stdout, cmd.Stderr = os.Stdin, os.Stdout, os.Stderr
	if err := cmd.Run(); err != nil {
		fmt.Fprintf(os.Stderr, "面板退出: %v\n", err)
		os.Exit(1)
	}
}

// installed 判断「旁边已经有匹配当前 exe 版本的 HDSL 目录」。
func installed(marker, inner, want string) bool {
	if _, err := os.Stat(inner); err != nil {
		return false
	}
	data, err := os.ReadFile(marker)
	if err != nil {
		return false
	}
	return strings.TrimSpace(string(data)) == want
}

// extract 把内嵌的 `HDSL/` 覆盖解压到 dest。只覆盖同名文件，不删除目录——
// 数据在 `HDSL/data/`，升级时不能被清掉。
func extract(dest string) error {
	reader, err := zip.NewReader(bytes.NewReader(payload), int64(len(payload)))
	if err != nil {
		return err
	}
	separator := string(os.PathSeparator)
	for _, entry := range reader.File {
		name := filepath.Clean(filepath.FromSlash(entry.Name))
		if name == "." || filepath.IsAbs(name) || strings.HasPrefix(name, ".."+separator) {
			return fmt.Errorf("载荷里有非法路径: %q", entry.Name)
		}
		target := filepath.Join(dest, name)
		if entry.FileInfo().IsDir() {
			if err := os.MkdirAll(target, 0o755); err != nil {
				return err
			}
			continue
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return err
		}
		if err := copyEntry(entry, target); err != nil {
			return err
		}
	}
	return nil
}

func copyEntry(entry *zip.File, target string) error {
	source, err := entry.Open()
	if err != nil {
		return err
	}
	defer source.Close()
	// 先写临时文件再改名：解压到一半失败不会留下半个 HDSL.exe。
	staging := target + ".hdls-tmp"
	out, err := os.OpenFile(staging, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0o755)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, source); err != nil {
		out.Close()
		os.Remove(staging)
		return err
	}
	if err := out.Close(); err != nil {
		os.Remove(staging)
		return err
	}
	return os.Rename(staging, target)
}

func fail(format string, args ...any) {
	fmt.Fprintf(os.Stderr, format+"\n", args...)
	// 双击启动时控制台会随进程退出消失，留几秒让人看清错误。
	time.Sleep(8 * time.Second)
	os.Exit(1)
}
