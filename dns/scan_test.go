package dns

import (
	"context"
	"net"
	"os"
	"slices"
	"testing"
	"time"
)

// answer turns a question into a reply signed off by the SOA of `owner`.
func answer(question []byte, owner string) []byte {
	reply := slices.Clone(question[:len(question)-11]) // without the EDNS record
	reply[2] |= 0x80
	reply[9], reply[11] = 1, 0
	for len(owner) > 0 {
		label := owner
		if i := slices.Index([]byte(owner), '.'); i >= 0 {
			label, owner = owner[:i], owner[i+1:]
		} else {
			owner = ""
		}
		reply = append(append(reply, byte(len(label))), label...)
	}
	return append(reply, 0, 0, typeSOA, 0, 1, 0, 0, 0, 0, 0, 0)
}

func TestFromZoneTakesOnlyTheServersOwnAnswer(t *testing.T) {
	zones := []string{"a.t.example.com"}
	question := scanQuestion(7, zones[0])
	if fromZone(question, zones) {
		t.Error("a question passed as an answer")
	}
	for owner, want := range map[string]bool{"a.t.example.com": true, "t.example.com": true, "example.com": false, "com": false} {
		if got := fromZone(answer(question, owner), zones); got != want {
			t.Errorf("SOA of %s: got %v", owner, got)
		}
	}
	refused := answer(question, zones[0])
	refused[3] |= 3
	if fromZone(refused, zones) {
		t.Error("NXDOMAIN passed")
	}
	invented := answer(question, zones[0])
	invented[7] = 1
	if fromZone(invented, zones) {
		t.Error("an invented record passed")
	}
	whole := answer(question, zones[0])
	for i := range whole {
		fromZone(whole[:i], zones) // must not panic on a cut packet
	}
	loop := append(slices.Clone(whole[:12]), 0xc0, 12)
	if fromZone(loop, zones) {
		t.Error("a name that points at itself passed")
	}
}

func TestScanKeepsTheResolverThatAnswers(t *testing.T) {
	if tiesSockets {
		// A tied socket cannot reach this machine itself.
		untied(t)
	}
	conn, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	go func() {
		buffer := make([]byte, 1500)
		for {
			n, from, err := conn.ReadFrom(buffer)
			if err != nil {
				return
			}
			_, _ = conn.WriteTo(answer(buffer[:n], "a.t.example.com"), from)
		}
	}()
	port := uint16(conn.LocalAddr().(*net.UDPAddr).Port)
	s := newScanner([]server{{Zone: "a.t.example.com"}})
	s.wait = 50 * time.Millisecond
	last := [3]int{}
	good, err := s.run(context.Background(), []string{"127.0.0.1", "127.0.0.1", "192.0.2.1", "nonsense"}, port, func(done, total, found int) { last = [3]int{done, total, found} })
	if err != nil || !slices.Equal(good, []string{"127.0.0.1"}) {
		t.Fatalf("kept %v, %v", good, err)
	}
	if last != [3]int{6, 6, 1} {
		t.Errorf("reported %v", last)
	}
}

func TestScanResultIsKept(t *testing.T) {
	dir := t.TempDir()
	if err := saveScan(dir, []string{"10.0.0.1", "10.0.0.2"}); err != nil {
		t.Fatal(err)
	}
	// An empty result is no news: another network may still need the old one.
	if err := saveScan(dir, nil); err != nil {
		t.Fatal(err)
	}
	if got := loadScan(dir); !slices.Equal(got, []string{"10.0.0.1", "10.0.0.2"}) {
		t.Errorf("loaded %v", got)
	}
	list := candidates(config{Resolvers: []string{"10.9.9.9", "127.0.0.1", "::1"}, CacheDir: dir}, server{Resolvers: []string{"10.8.8.8"}})
	if !slices.Equal(list[:4], []string{"10.9.9.9", "10.0.0.1", "10.0.0.2", "10.8.8.8"}) {
		t.Errorf("tried in the order %v", list[:4])
	}
	if len(candidates(config{Country: "IR", CacheDir: dir}, server{})) < 2000 {
		t.Error("the country's resolvers are missing")
	}
	if _, err := os.Stat(dir + "/" + scanFile); err != nil {
		t.Error(err)
	}
}

func untied(t *testing.T) {
	before := findInterface
	findInterface = func() int { return 0 }
	t.Cleanup(func() { findInterface = before })
}
