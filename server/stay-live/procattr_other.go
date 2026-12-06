// SPDX-License-Identifier: Apache-2.0

//go:build !linux

package main

import "os/exec"

// dieWithParent does nothing here: only Linux (where the server runs) can tie a child's life to its parent's.
func dieWithParent(*exec.Cmd) {}
