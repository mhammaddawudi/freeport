package dns

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sync"
	"time"

	"github.com/getlantern/soar"
)

const (
	racers     = 3                // servers tried at the same time
	stagger    = 4 * time.Second  // head start of each server over the next one
	proofLimit = 75 * time.Second // how long one server gets to carry a real page, the search for resolvers included
	proofHost  = "www.gstatic.com"
	failStreak = 4 // connections in a row that must fail before the servers are raced again
)

var errNoServer = errors.New("no server answered")

// tunnel is a server that has carried real data.
type tunnel struct {
	server server
	client *soar.Client
}

// pool keeps one working server open, and finds another when it stops carrying anything.
type pool struct {
	servers []server
	open    func(server) (*soar.Client, error)
	prove   func(context.Context, *soar.Client) error
	say     func(format string, args ...any)
	life    context.Context // a search outlives the connection that asked for it
	lost    func()          // called when a later search finds nothing: the app then shows that and starts over

	mu      sync.Mutex
	current *tunnel
	fails   int
	finding chan struct{} // open while a race runs
	lastErr error
}

// find races the servers and keeps the first that proves itself.
func (p *pool) find(ctx context.Context) error {
	p.mu.Lock()
	if p.current != nil {
		p.mu.Unlock()
		return nil
	}
	if p.finding == nil {
		p.finding = make(chan struct{})
		go p.search(p.finding)
	}
	running := p.finding
	p.mu.Unlock()
	select {
	case <-running:
	case <-ctx.Done():
		return ctx.Err()
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.current != nil {
		return nil
	}
	return p.lastErr
}

func (p *pool) search(done chan struct{}) {
	winner, err := p.race(p.life)
	p.mu.Lock()
	p.current, p.lastErr, p.fails, p.finding = winner, err, 0, nil
	p.mu.Unlock()
	close(done)
	if err != nil && p.lost != nil {
		p.lost()
	}
}

func (p *pool) race(parent context.Context) (*tunnel, error) {
	ctx, cancel := context.WithCancel(parent)
	defer cancel()
	results := make(chan *tunnel)
	slots := make(chan struct{}, racers)
	var all sync.WaitGroup
	for i, s := range p.servers {
		all.Add(1)
		go func() {
			defer all.Done()
			select {
			case <-time.After(time.Duration(i) * stagger):
			case <-ctx.Done():
				return
			}
			select {
			case slots <- struct{}{}:
				defer func() { <-slots }()
			case <-ctx.Done():
				return
			}
			t, err := p.try(ctx, s)
			if err != nil {
				if ctx.Err() == nil {
					p.say("[-] dns: %s: %v", s.Name, err)
				}
				return
			}
			select {
			case results <- t:
			case <-ctx.Done():
				t.client.Close()
			}
		}()
	}
	go func() { all.Wait(); close(results) }()
	if t, ok := <-results; ok {
		return t, nil
	}
	if parent.Err() != nil {
		return nil, parent.Err()
	}
	return nil, errNoServer
}

func (p *pool) try(parent context.Context, s server) (*tunnel, error) {
	ctx, cancel := context.WithTimeout(parent, proofLimit)
	defer cancel()
	client, err := p.open(s)
	if err != nil {
		return nil, err
	}
	p.say("[*] dns: trying %s", s.Name)
	if err := p.prove(ctx, client); err != nil {
		client.Close()
		return nil, err
	}
	return &tunnel{server: s, client: client}, nil
}

// dial opens a connection through the current server, racing for a new one when there is none.
func (p *pool) dial(ctx context.Context, addr string) (net.Conn, error) {
	if err := p.find(ctx); err != nil {
		return nil, err
	}
	p.mu.Lock()
	t := p.current
	p.mu.Unlock()
	if t == nil {
		return nil, errNoServer
	}
	conn, err := t.client.DialContext(ctx, "tcp", addr)
	p.report(t, err == nil || t.client.Established())
	return conn, err
}

// report counts failures. A site that refuses is no fault of the tunnel, so only those without a session count.
func (p *pool) report(t *tunnel, ok bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.current != t {
		return
	}
	if ok {
		p.fails = 0
		return
	}
	p.fails++
	if p.fails >= failStreak {
		p.say("[-] dns: %s stopped answering", t.server.Name)
		p.current = nil
		go t.client.Close()
	}
}

func (p *pool) active() *tunnel {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.current
}

func (p *pool) close() {
	p.mu.Lock()
	t := p.current
	p.current = nil
	p.mu.Unlock()
	if t != nil {
		t.client.Close()
	}
}

// opener makes clients that look for working resolvers by themselves, starting from those that worked before.
func opener(cfg config) func(server) (*soar.Client, error) {
	return func(s server) (*soar.Client, error) {
		out := newOutside()
		return soar.NewClient(soar.Config{
			Zone:      s.Zone,
			ServerKey: s.Key,
			Discovery: soar.Discovery{
				Enabled:     true,
				Country:     cfg.Country,
				Candidates:  candidates(cfg, s),
				Want:        12,
				Concurrency: 40,
				Pace:        30 * time.Millisecond,
				Cache:       newCache(cfg.CacheDir, s.Zone),
			},
			ListenPacket: out.listenPacket,
			DialTCP:      out.dialTCP,
			Logger:       slog.New(slog.DiscardHandler),
		})
	}
}

// fetchProof loads a tiny page through the tunnel: a session alone does not show that the server lets anything out.
func fetchProof(ctx context.Context, client *soar.Client) error {
	conn, err := client.DialContext(ctx, "tcp", proofHost+":80")
	if err != nil {
		if !client.Established() {
			return errors.New("no answer over any resolver")
		}
		return fmt.Errorf("answers, but opens nothing: %w", err)
	}
	defer conn.Close()
	if limit, ok := ctx.Deadline(); ok {
		_ = conn.SetDeadline(limit)
	}
	if _, err := fmt.Fprintf(conn, "GET /generate_204 HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", proofHost); err != nil {
		return err
	}
	reply, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		return fmt.Errorf("answers, but carries nothing: %w", err)
	}
	defer reply.Body.Close()
	if reply.StatusCode != http.StatusNoContent {
		return fmt.Errorf("answered %d instead of an empty page", reply.StatusCode)
	}
	return nil
}
