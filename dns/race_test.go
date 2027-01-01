package dns

import (
	"context"
	"errors"
	"io"
	"net"
	"slices"
	"testing"
	"time"

	"github.com/getlantern/soar"
)

func testPool(t *testing.T, works map[string]bool) (*pool, chan struct{}) {
	ctx, cancel := context.WithCancel(context.Background())
	t.Cleanup(cancel)
	lost := make(chan struct{}, 1)
	names := make(map[*soar.Client]string)
	key, _ := decodeBase64(testKey)
	p := &pool{
		say: func(string, ...any) {}, life: ctx, lost: func() { lost <- struct{}{} },
		open: func(s server) (*soar.Client, error) {
			client, err := soar.NewClient(soar.Config{Zone: s.Zone, ServerKey: key, Resolvers: []string{"127.0.0.1:9"}})
			names[client] = s.Name
			return client, err
		},
		prove: func(_ context.Context, client *soar.Client) error {
			if works[names[client]] {
				return nil
			}
			return errors.New("no")
		},
	}
	return p, lost
}

func TestTheServerThatCarriesIsKept(t *testing.T) {
	p, _ := testPool(t, map[string]bool{"good": true})
	p.servers = []server{{Name: "good", Zone: "a.example.com"}}
	if err := p.find(context.Background()); err != nil {
		t.Fatal(err)
	}
	defer p.close()
	if p.active().server.Name != "good" {
		t.Fatal("another server is in use")
	}
	current := p.active()
	for range failStreak - 1 {
		p.report(current, false)
	}
	p.report(current, true)
	p.report(current, false)
	if p.active() == nil {
		t.Fatal("dropped although it answered in between")
	}
	for range failStreak {
		p.report(current, false)
	}
	if p.active() != nil {
		t.Fatal("kept although it stopped answering")
	}
}

func TestLosingEveryServerIsReported(t *testing.T) {
	p, lost := testPool(t, nil)
	p.servers = []server{{Name: "bad", Zone: "a.example.com"}}
	if err := p.find(context.Background()); !errors.Is(err, errNoServer) {
		t.Fatalf("answered %v", err)
	}
	select {
	case <-lost:
	case <-time.After(time.Second):
		t.Fatal("nobody was told")
	}
}

func TestCacheKeepsNewestFirst(t *testing.T) {
	c := newCache(t.TempDir(), "a.example.com")
	c.Store([]string{"1", "2"})
	c.Store([]string{"3", "1"})
	if got := c.Load(); !slices.Equal(got, []string{"3", "1", "2"}) {
		t.Errorf("loaded %v", got)
	}
}

func TestSocksPassesTheNameOn(t *testing.T) {
	near, far := net.Pipe()
	asked := make(chan string, 1)
	go handleSocks(context.Background(), far, func(_ context.Context, addr string) (net.Conn, error) {
		asked <- addr
		one, two := net.Pipe()
		go func() { _, _ = io.Copy(two, two) }()
		return one, nil
	}, nil)
	_ = near.SetDeadline(time.Now().Add(3 * time.Second))
	exchange := func(send []byte, want int) []byte {
		if _, err := near.Write(send); err != nil {
			t.Fatal(err)
		}
		got := make([]byte, want)
		if _, err := io.ReadFull(near, got); err != nil {
			t.Fatal(err)
		}
		return got
	}
	exchange([]byte{5, 1, 0}, 2)
	request := append([]byte{5, 1, 0, 3, 11}, "example.com"...)
	if got := exchange(append(request, 1, 187), 10); got[1] != replyOK {
		t.Fatalf("answered %d", got[1])
	}
	if addr := <-asked; addr != "example.com:443" {
		t.Errorf("dialled %s", addr)
	}
	if got := exchange([]byte("ping"), 4); string(got) != "ping" {
		t.Errorf("carried %q", got)
	}
}
