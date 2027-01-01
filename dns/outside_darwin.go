//go:build !ios

package dns

import (
	"syscall"

	"golang.org/x/sys/unix"
)

const tiesSockets = true

func tie(index int) func(string, string, syscall.RawConn) error {
	if index == 0 {
		return nil
	}
	return func(_, _ string, conn syscall.RawConn) error {
		var failed error
		err := conn.Control(func(fd uintptr) {
			failed = unix.SetsockoptInt(int(fd), unix.IPPROTO_IP, unix.IP_BOUND_IF, index)
		})
		if err != nil {
			return err
		}
		return failed
	}
}
