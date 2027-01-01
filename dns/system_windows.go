package dns

import (
	"unsafe"

	"golang.org/x/sys/windows"
)

// systemResolvers reads those of every network adapter that is up.
func systemResolvers() []string {
	size := uint32(16 << 10)
	for range 3 {
		buffer := make([]byte, size)
		first := (*windows.IpAdapterAddresses)(unsafe.Pointer(&buffer[0]))
		err := windows.GetAdaptersAddresses(windows.AF_INET, windows.GAA_FLAG_SKIP_ANYCAST|windows.GAA_FLAG_SKIP_MULTICAST, 0, first, &size)
		if err == windows.ERROR_BUFFER_OVERFLOW {
			continue
		}
		if err != nil {
			return nil
		}
		var list []string
		for one := first; one != nil; one = one.Next {
			if one.OperStatus != windows.IfOperStatusUp {
				continue
			}
			for server := one.FirstDnsServerAddress; server != nil; server = server.Next {
				if ip := server.Address.IP(); ip != nil {
					list = append(list, ip.String())
				}
			}
		}
		return list
	}
	return nil
}
