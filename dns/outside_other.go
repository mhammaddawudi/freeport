//go:build (!darwin && !windows) || ios

package dns

import "syscall"

const tiesSockets = false

func tie(int) func(string, string, syscall.RawConn) error { return nil }
