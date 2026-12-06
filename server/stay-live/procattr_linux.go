// SPDX-License-Identifier: Apache-2.0
package main

import (
	"os/exec"
	"syscall"
)

// dieWithParent has the kernel kill cmd when the keeper dies, however it dies: an ffmpeg left behind would go on
// sending to Twitch or an extra output with nobody to stop it. (Strictly, when the thread that started it ends; Go
// keeps its threads for the life of the process.)
func dieWithParent(cmd *exec.Cmd) {
	if cmd.SysProcAttr == nil {
		cmd.SysProcAttr = &syscall.SysProcAttr{}
	}
	cmd.SysProcAttr.Pdeathsig = syscall.SIGKILL
}
