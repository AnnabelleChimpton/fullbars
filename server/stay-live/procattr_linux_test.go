// SPDX-License-Identifier: Apache-2.0
package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

// A keeper that dies without closing its outputs (killed, out of memory) takes its ffmpeg with it: one left running
// would keep sending to Twitch. The test runs a keeper-like child process (this test binary again) that starts an
// output, kills it the hard way, and checks the output's process is gone.
func TestFFmpegDiesWithTheKeeper(t *testing.T) {
	if pidFile := os.Getenv("STAYLIVE_TEST_CHILD"); pidFile != "" {
		cmd := func(string) *exec.Cmd { return exec.Command("sh", "-c", "echo $$ > '"+pidFile+"'; exec sleep 60") }
		newFFmpegOutWith("rtmp://example/app/k", func(string) {}, cmd).start()
		time.Sleep(time.Minute) // until the parent kills it
		return
	}
	pidFile := filepath.Join(t.TempDir(), "ffmpeg.pid")
	child := exec.Command(os.Args[0], "-test.run=^TestFFmpegDiesWithTheKeeper$")
	child.Env = append(os.Environ(), "STAYLIVE_TEST_CHILD="+pidFile)
	if err := child.Start(); err != nil {
		t.Fatal(err)
	}
	pid := 0
	waitFor(t, "the child's ffmpeg to start", 10*time.Second, func() bool {
		b, err := os.ReadFile(pidFile)
		pid, _ = strconv.Atoi(strings.TrimSpace(string(b)))
		return err == nil && pid > 0
	}, nil)
	if !processRunning(pid) {
		t.Fatal("the child's ffmpeg isn't running")
	}
	_ = child.Process.Signal(syscall.SIGKILL)
	_ = child.Wait()
	waitFor(t, "the orphaned ffmpeg to die", 5*time.Second, func() bool { return !processRunning(pid) }, nil)
}
