package dns

import (
	"math/bits"
	"syscall"

	"golang.org/x/sys/windows"
)

const (
	tiesSockets = true
	ipUnicastIf = 31 // takes the index in network byte order
)

func tie(index int) func(string, string, syscall.RawConn) error {
	if index == 0 {
		return nil
	}
	return func(_, _ string, conn syscall.RawConn) error {
		var failed error
		err := conn.Control(func(fd uintptr) {
			failed = windows.SetsockoptInt(windows.Handle(fd), windows.IPPROTO_IP, ipUnicastIf, int(int32(bits.ReverseBytes32(uint32(index)))))
		})
		if err != nil {
			return err
		}
		return failed
	}
}
