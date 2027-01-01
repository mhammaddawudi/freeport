package dns

import (
	"context"
	"crypto/rand"
	"encoding/base32"
	"encoding/binary"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	scanRounds = 3
	scanPace   = 5 * time.Millisecond // between questions: quick enough, and no flood for a phone's line
	scanWait   = 4 * time.Second      // for late answers at the end of a round
	scanFile   = "scanned.txt"
	typeSOA    = 6
)

// scanner asks every resolver a question of the shape the tunnel uses, and keeps those that bring back the
// answer of the tunnel server's own zone. Resolvers that invent answers or drop long names do not pass.
type scanner struct {
	zones []string
	wait  time.Duration

	mu    sync.Mutex
	sent  map[netip.Addr]time.Time
	found map[netip.Addr]time.Duration
}

func newScanner(servers []server) *scanner {
	s := &scanner{wait: scanWait, sent: make(map[netip.Addr]time.Time), found: make(map[netip.Addr]time.Duration)}
	for _, one := range servers {
		s.zones = append(s.zones, one.Zone)
	}
	return s
}

// run scans the list and returns the resolvers that passed, the quickest first.
func (s *scanner) run(ctx context.Context, list []string, port uint16, progress func(done, total, found int)) ([]string, error) {
	packets, err := newOutside().listenPacket(ctx, "udp4", ":0")
	if err != nil {
		return nil, err
	}
	conn := packets.(*net.UDPConn)
	defer conn.Close()
	_ = conn.SetReadBuffer(1 << 20)
	go s.collect(conn)

	var targets []netip.Addr
	seen := make(map[netip.Addr]bool)
	for _, text := range list {
		if a, err := netip.ParseAddr(strings.TrimSuffix(text, ":53")); err == nil && a.Is4() && !seen[a] {
			seen[a] = true
			targets = append(targets, a)
		}
	}
	total := len(targets) * scanRounds
	for round := range scanRounds {
		for i, target := range targets {
			if s.has(target) {
				continue
			}
			question := scanQuestion(uint16(i), s.zones[(round+i)%len(s.zones)])
			s.mu.Lock()
			s.sent[target] = time.Now()
			s.mu.Unlock()
			_, _ = conn.WriteToUDPAddrPort(question, netip.AddrPortFrom(target, port))
			if i%100 == 0 {
				progress(round*len(targets)+i, total, s.count())
			}
			if !pause(ctx, scanPace) {
				return s.ranked(), ctx.Err()
			}
		}
		if !pause(ctx, s.wait) {
			return s.ranked(), ctx.Err()
		}
	}
	progress(total, total, s.count())
	return s.ranked(), nil
}

func (s *scanner) collect(conn *net.UDPConn) {
	buffer := make([]byte, 4096)
	for {
		n, from, err := conn.ReadFromUDPAddrPort(buffer)
		if err != nil {
			return
		}
		if !fromZone(buffer[:n], s.zones) {
			continue
		}
		s.mu.Lock()
		a := from.Addr().Unmap()
		if at, asked := s.sent[a]; asked {
			if _, known := s.found[a]; !known {
				s.found[a] = time.Since(at)
			}
		}
		s.mu.Unlock()
	}
}

func (s *scanner) has(a netip.Addr) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	_, ok := s.found[a]
	return ok
}

func (s *scanner) count() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.found)
}

func (s *scanner) ranked() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	order := make([]netip.Addr, 0, len(s.found))
	for a := range s.found {
		order = append(order, a)
	}
	sort.Slice(order, func(i, j int) bool { return s.found[order[i]] < s.found[order[j]] })
	list := make([]string, len(order))
	for i, a := range order {
		list[i] = a.String()
	}
	return list
}

// scanQuestion is a TXT question about a random name as long as those the tunnel starts with.
func scanQuestion(id uint16, zone string) []byte {
	var random [32]byte
	_, _ = rand.Read(random[:])
	label := strings.ToLower(base32.StdEncoding.WithPadding(base32.NoPadding).EncodeToString(random[:]))[:50]
	message := binary.BigEndian.AppendUint16(nil, id)
	message = append(message, 1, 0, 0, 1, 0, 0, 0, 0, 0, 1)
	for _, part := range append([]string{label, "zz"}, strings.Split(zone, ".")...) {
		message = append(append(message, byte(len(part))), part...)
	}
	message = append(message, 0, 0, 16, 0, 1)
	return append(message, 0, 0, 41, 4, 208, 0, 0, 0, 0, 0, 0)
}

// fromZone reports an answer without error or invented records, signed off by the zone's own SOA. The SOA of a
// zone above it, such as the registry's, means that the question never reached the server.
func fromZone(message []byte, zones []string) bool {
	if len(message) < 12 || message[2]&0x80 == 0 || message[3]&0x0f != 0 {
		return false
	}
	questions, answers := binary.BigEndian.Uint16(message[4:]), binary.BigEndian.Uint16(message[6:])
	if questions != 1 || answers != 0 || binary.BigEndian.Uint16(message[8:]) == 0 {
		return false
	}
	_, at, ok := readName(message, 12)
	if !ok {
		return false
	}
	owner, at, ok := readName(message, at+4)
	if !ok || at+2 > len(message) || binary.BigEndian.Uint16(message[at:]) != typeSOA {
		return false
	}
	for _, zone := range zones {
		// An account's zone can sit one label below the server's own.
		_, parent, _ := strings.Cut(zone, ".")
		if owner == zone || owner == parent && strings.Count(parent, ".") >= 2 {
			return true
		}
	}
	return false
}

// readName reads a name at an offset, following compression, and returns the offset after it.
func readName(message []byte, at int) (name string, next int, ok bool) {
	var parts []string
	for jumps := 0; jumps < 10; {
		if at < 0 || at >= len(message) {
			return "", 0, false
		}
		size := int(message[at])
		switch {
		case size == 0:
			if next == 0 {
				next = at + 1
			}
			return strings.ToLower(strings.Join(parts, ".")), next, true
		case size&0xc0 == 0xc0:
			if at+1 >= len(message) {
				return "", 0, false
			}
			if next == 0 {
				next = at + 2
			}
			at = (size&0x3f)<<8 | int(message[at+1])
			jumps++
		default:
			if at+1+size > len(message) || len(parts) > 127 {
				return "", 0, false
			}
			parts = append(parts, string(message[at+1:at+1+size]))
			at += 1 + size
		}
	}
	return "", 0, false
}

func pause(ctx context.Context, d time.Duration) bool {
	select {
	case <-time.After(d):
		return true
	case <-ctx.Done():
		return false
	}
}

func saveScan(dir string, list []string) error {
	if dir == "" || len(list) == 0 {
		return nil
	}
	return os.WriteFile(filepath.Join(dir, scanFile), []byte(strings.Join(list, "\n")+"\n"), 0o600)
}

func loadScan(dir string) []string {
	if dir == "" {
		return nil
	}
	raw, err := os.ReadFile(filepath.Join(dir, scanFile))
	if err != nil {
		return nil
	}
	return strings.Fields(string(raw))
}
