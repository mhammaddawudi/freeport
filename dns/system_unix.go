//go:build !windows

package dns

import (
	"os"
	"strings"
)

// systemResolvers reads those the system was given. Android has no such file; its app sends them along.
func systemResolvers() []string {
	raw, err := os.ReadFile("/etc/resolv.conf")
	if err != nil {
		return nil
	}
	var list []string
	for _, line := range strings.Split(string(raw), "\n") {
		if fields := strings.Fields(line); len(fields) == 2 && fields[0] == "nameserver" {
			list = append(list, fields[1])
		}
	}
	return list
}
