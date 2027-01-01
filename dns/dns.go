// Package dns carries connections inside DNS questions, for networks where only DNS still gets out.
//
// It reads its settings as JSON from standard input, looks for a server that carries real data, and serves SOCKS5
// on a local port. The host app follows it by its log lines: "ready" when it carries data, "stats" while it runs.
// It ends when standard input closes, so it never outlives the app that started it.
package dns

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"sync"
	"time"
)

type config struct {
	Listen    string   `json:"listen"`
	Links     []string `json:"links"`
	Resolvers []string `json:"resolvers"`
	Country   string   `json:"country"`
	CacheDir  string   `json:"cache_dir"`
	Scan      bool     `json:"scan"` // look for working resolvers and end, instead of connecting
}

const statsEvery = 20 * time.Second

// Run reads settings from in and writes log lines to out until in is closed or nothing carries any more.
func Run(in io.Reader, out io.Writer) error {
	input := bufio.NewReader(in)
	line, err := input.ReadBytes('\n')
	if err != nil && len(line) == 0 {
		return fmt.Errorf("no settings: %w", err)
	}
	var cfg config
	if err := json.Unmarshal(line, &cfg); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	var lock sync.Mutex
	say := func(format string, args ...any) {
		lock.Lock()
		defer lock.Unlock()
		fmt.Fprintf(out, format+"\n", args...)
	}
	servers := readServers(cfg.Links, say)
	if len(servers) == 0 {
		return errors.New("no server to use")
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		_, _ = io.Copy(io.Discard, input)
		cancel()
	}()

	if cfg.Scan {
		return scan(ctx, cfg, servers, say)
	}
	listener, err := net.Listen("tcp", cfg.Listen)
	if err != nil {
		return err
	}
	p := &pool{servers: servers, open: opener(cfg), prove: fetchProof, say: say, life: ctx, lost: cancel}
	defer p.close()
	if err := p.find(ctx); err != nil {
		listener.Close()
		return err
	}
	say("ready %s", p.active().server.Name)
	go report(ctx, p, say)
	return serveSocks(ctx, listener, p.dial, newResolver(p.dial))
}

// scan goes through every resolver there is and leaves those that work for the next connection.
func scan(ctx context.Context, cfg config, servers []server, say func(string, ...any)) error {
	var links []string
	for _, s := range servers {
		links = append(links, s.Resolvers...)
	}
	list := candidates(cfg, server{Resolvers: links})
	good, err := newScanner(servers).run(ctx, list, 53, func(done, total, found int) {
		say("scan %d %d %d", done, total, found)
	})
	if err != nil {
		return err
	}
	if err := saveScan(cfg.CacheDir, good); err != nil {
		return err
	}
	say("scanned %d", len(good))
	return nil
}

func readServers(links []string, say func(string, ...any)) []server {
	seen := make(map[string]bool)
	var servers []server
	for _, link := range links {
		s, err := parseLink(link)
		if err != nil {
			say("[-] dns: a server was left out: %v", err)
			continue
		}
		if !seen[s.Zone] {
			seen[s.Zone] = true
			servers = append(servers, s)
		}
	}
	return servers
}

// report tells the app which server is in use, over how many resolvers, and how long an answer takes.
func report(ctx context.Context, p *pool, say func(string, ...any)) {
	tick := time.NewTicker(statsEvery)
	defer tick.Stop()
	for {
		if t := p.active(); t != nil {
			working, best := 0, time.Duration(0)
			for _, s := range t.client.PathStats() {
				if !s.Verified || s.Suspended {
					continue
				}
				working++
				if s.RTT > 0 && (best == 0 || s.RTT < best) {
					best = s.RTT
				}
			}
			say("stats resolvers=%d rtt=%d server=%s", working, best.Milliseconds(), t.server.Name)
		}
		select {
		case <-tick.C:
		case <-ctx.Done():
			return
		}
	}
}
