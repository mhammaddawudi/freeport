package dns

import (
	"context"
	"net"
	"net/netip"
	"time"
)

// Freeport's own TUN interface on a desktop: questions sent into it would come back here in a circle.
var ownTun = netip.MustParsePrefix("172.19.0.0/30")

// outside opens the sockets that leave this device. On a desktop they are tied to the real network interface, so
// TUN mode never takes them in; on Android the app is left out of its own VPN and nothing has to be tied.
type outside struct {
	index int // 0 leaves the way to the system
}

func newOutside() outside {
	if !tiesSockets {
		return outside{}
	}
	return outside{index: findInterface()}
}

func (o outside) listenPacket(ctx context.Context, network, address string) (net.PacketConn, error) {
	if o.index != 0 {
		network = "udp4" // the only kind of socket that can be tied on every system
	}
	config := net.ListenConfig{Control: tie(o.index)}
	return config.ListenPacket(ctx, network, address)
}

func (o outside) dialTCP(ctx context.Context, network, address string) (net.Conn, error) {
	dialer := net.Dialer{Timeout: 5 * time.Second, Control: tie(o.index)}
	return dialer.DialContext(ctx, network, address)
}

var findInterface = outsideIndex

// outsideIndex is the interface the system sends through, or another real one while Freeport's TUN is up.
func outsideIndex() int {
	own := netip.Addr{}
	if conn, err := net.Dial("udp4", "8.8.8.8:53"); err == nil {
		own = conn.LocalAddr().(*net.UDPAddr).AddrPort().Addr().Unmap()
		conn.Close()
	}
	interfaces, err := net.Interfaces()
	if err != nil {
		return 0
	}
	spare := 0
	for _, one := range interfaces {
		if one.Flags&net.FlagUp == 0 || one.Flags&net.FlagLoopback != 0 {
			continue
		}
		for _, a := range interfaceAddresses(one) {
			if a == own && !ownTun.Contains(a) {
				return one.Index
			}
			if spare == 0 && one.Flags&net.FlagPointToPoint == 0 && !ownTun.Contains(a) && !a.IsLinkLocalUnicast() {
				spare = one.Index
			}
		}
	}
	return spare
}

func interfaceAddresses(one net.Interface) []netip.Addr {
	found, err := one.Addrs()
	if err != nil {
		return nil
	}
	var list []netip.Addr
	for _, a := range found {
		if prefix, err := netip.ParsePrefix(a.String()); err == nil && prefix.Addr().Unmap().Is4() {
			list = append(list, prefix.Addr().Unmap())
		}
	}
	return list
}

// usable leaves out resolvers that cannot be asked from here: this device itself, and Freeport's TUN.
func usable(list []string) []string {
	var kept []string
	for _, text := range list {
		if a, err := netip.ParseAddr(text); err == nil && (a.Is4() || !tiesSockets) && !a.IsLoopback() && !a.IsUnspecified() && !ownTun.Contains(a) {
			kept = append(kept, text)
		}
	}
	return kept
}
