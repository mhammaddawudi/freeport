package main

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/xtls/xray-core/core"

	_ "github.com/xtls/xray-core/app/dispatcher"
	_ "github.com/xtls/xray-core/app/log"
	_ "github.com/xtls/xray-core/app/policy"
	_ "github.com/xtls/xray-core/app/proxyman/inbound"
	_ "github.com/xtls/xray-core/app/proxyman/outbound"
	_ "github.com/xtls/xray-core/app/router"
	_ "github.com/xtls/xray-core/main/json"
	_ "github.com/xtls/xray-core/proxy/freedom"
	_ "github.com/xtls/xray-core/proxy/shadowsocks"
	_ "github.com/xtls/xray-core/proxy/socks"
	_ "github.com/xtls/xray-core/proxy/trojan"
	_ "github.com/xtls/xray-core/proxy/vless/outbound"
	_ "github.com/xtls/xray-core/proxy/vmess/outbound"
	_ "github.com/xtls/xray-core/transport/internet/grpc"
	_ "github.com/xtls/xray-core/transport/internet/headers/http"
	_ "github.com/xtls/xray-core/transport/internet/headers/noop"
	_ "github.com/xtls/xray-core/transport/internet/httpupgrade"
	_ "github.com/xtls/xray-core/transport/internet/reality"
	_ "github.com/xtls/xray-core/transport/internet/splithttp"
	_ "github.com/xtls/xray-core/transport/internet/tagged/taggedimpl"
	_ "github.com/xtls/xray-core/transport/internet/tcp"
	_ "github.com/xtls/xray-core/transport/internet/tls"
	_ "github.com/xtls/xray-core/transport/internet/udp"
	_ "github.com/xtls/xray-core/transport/internet/websocket"
)

const (
	knockParallel = 200
	knockTimeout  = 2 * time.Second
	batchSize     = 60
	answerTimeout = 8 * time.Second
	// A config this fast is taken without looking at the next.
	goodKbps = 400
)

var (
	answerURL = "http://cp.cloudflare.com/generate_204"
	speedURL  = "https://speed.cloudflare.com/__down?bytes=3000000"
)

type configsSettings struct {
	Links []string `json:"links"` // best first
	Port  int      `json:"port"`
}

type sieveSettings struct {
	Text    string `json:"text"`    // links or a subscription, in the order to try them
	Knock   int    `json:"knock"`   // how many that answer a bare connection are enough; 0 tests every link
	Healthy int    `json:"healthy"` // how many that carry are enough
	Speed   int    `json:"speed"`   // how many of the quickest are measured
	Seconds int    `json:"seconds"` // for the whole of it, speed apart
}

// tested is a link with what was learned about it. Delay is in ms, -1 for one that did not carry.
type tested struct {
	linkInfo
	Delay int64 `json:"delay"`
	Kbps  int64 `json:"kbps"`
	link  shareLink
}

// runConfigs serves SOCKS5 on a port through the first good one of its links.
func runConfigs(ctx context.Context, settings []byte, say func(string)) error {
	var wanted configsSettings
	if err := json.Unmarshal(settings, &wanted); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	var links []shareLink
	for _, raw := range wanted.Links {
		if link, ok := parseShareLink(raw); ok {
			links = append(links, link)
		}
	}
	for group := range slices.Chunk(links, 6) {
		best, found := choose(ctx, group, say)
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if !found {
			continue
		}
		server, err := serve([]shareLink{best.link}, []int{wanted.Port}, true)
		if err != nil {
			say(fmt.Sprintf("[-] configs: %v", err))
			continue
		}
		defer server.Close()
		tell(say, "using", best)
		say("ready")
		<-ctx.Done()
		return nil
	}
	return errors.New("none of the configs answered")
}

// choose tries a few at once and takes the best-ranked one that is fast enough, or else the fastest.
func choose(ctx context.Context, links []shareLink, say func(string)) (tested, bool) {
	var best tested
	found := false
	for _, one := range probe(ctx, links) {
		if one.Delay < 0 {
			tell(say, "result", one)
			continue
		}
		one.Kbps = measure(ctx, []tested{one}, 2500*time.Millisecond)[0].Kbps
		tell(say, "result", one)
		if !found || one.Kbps > best.Kbps {
			best, found = one, true
		}
		if best.Kbps >= goodKbps || ctx.Err() != nil {
			break
		}
	}
	return best, found
}

// runSieve looks for links that carry: a bare knock first, then a real request through each, then the speed of the
// quickest. It says "open n", "works n" and a line of JSON per finished link, and ends by itself.
func runSieve(ctx context.Context, settings []byte, say func(string)) error {
	var wanted sieveSettings
	if err := json.Unmarshal(settings, &wanted); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	links := parseLinks(wanted.Text)
	if len(links) == 0 {
		return errors.New("there is no usable config in it")
	}
	limited, cancel := context.WithTimeout(ctx, time.Duration(wanted.Seconds)*time.Second)
	defer cancel()
	if wanted.Knock > 0 {
		links = knock(limited, links, wanted.Knock)
		say("open " + strconv.Itoa(len(links)))
	}
	var working []tested
	for group := range slices.Chunk(links, batchSize) {
		if limited.Err() != nil || (wanted.Healthy > 0 && len(working) >= wanted.Healthy) {
			break
		}
		for _, one := range probe(limited, group) {
			if one.Delay >= 0 {
				working = append(working, one)
			}
			// One that time ran out on was not tested.
			if one.Delay >= 0 || limited.Err() == nil {
				tell(say, "result", one)
			}
		}
		say("works " + strconv.Itoa(len(working)))
	}
	if ctx.Err() != nil {
		return ctx.Err()
	}
	slices.SortStableFunc(working, func(a, b tested) int { return cmp.Compare(a.Delay, b.Delay) })
	for _, one := range working[:min(wanted.Speed, len(working))] {
		tell(say, "result", measure(ctx, []tested{one}, 2500*time.Millisecond)[0])
	}
	say("done")
	return nil
}

// knock keeps the links whose servers take a bare connection, quickest first.
func knock(ctx context.Context, links []shareLink, enough int) []shareLink {
	ctx, cancel := context.WithTimeout(ctx, 20*time.Second)
	defer cancel()
	type answer struct {
		link shareLink
		took time.Duration
	}
	var lock sync.Mutex
	var open []answer
	var next atomic.Int64
	var group sync.WaitGroup
	for range min(knockParallel, len(links)) {
		group.Go(func() {
			for ctx.Err() == nil {
				i := int(next.Add(1)) - 1
				if i >= len(links) {
					return
				}
				start := time.Now()
				dialer := net.Dialer{Timeout: knockTimeout}
				connection, err := dialer.DialContext(ctx, "tcp", net.JoinHostPort(links[i].host, strconv.Itoa(links[i].port)))
				if err != nil {
					continue
				}
				connection.Close()
				lock.Lock()
				open = append(open, answer{links[i], time.Since(start)})
				if len(open) >= enough {
					cancel()
				}
				lock.Unlock()
			}
		})
	}
	group.Wait()
	slices.SortStableFunc(open, func(a, b answer) int { return cmp.Compare(a.took, b.took) })
	kept := make([]shareLink, 0, len(open))
	for _, one := range open {
		kept = append(kept, one.link)
	}
	return kept
}

// probe asks for a small page through every link at once and answers in the order given.
func probe(ctx context.Context, links []shareLink) []tested {
	results := make([]tested, len(links))
	for i, link := range links {
		results[i] = tested{linkInfo: link.info(), Delay: -1, link: link}
	}
	ports, err := freePorts(len(links))
	if err != nil {
		return results
	}
	server, err := serve(links, ports, false)
	if err != nil {
		// One link Xray does not accept spoils the whole lot; halve until it is alone.
		if len(links) < 2 {
			return results
		}
		half := len(links) / 2
		return append(probe(ctx, links[:half]), probe(ctx, links[half:])...)
	}
	defer server.Close()
	var group sync.WaitGroup
	for i, port := range ports {
		group.Go(func() {
			client := through(port, answerTimeout)
			defer client.CloseIdleConnections()
			start := time.Now()
			request, _ := http.NewRequestWithContext(ctx, http.MethodGet, answerURL, nil)
			response, err := client.Do(request)
			if err != nil {
				return
			}
			response.Body.Close()
			if response.StatusCode == http.StatusNoContent || response.StatusCode == http.StatusOK {
				results[i].Delay = time.Since(start).Milliseconds()
			}
		})
	}
	group.Wait()
	return results
}

// measure downloads through each link for at most window.
func measure(ctx context.Context, links []tested, window time.Duration) []tested {
	plain := make([]shareLink, len(links))
	for i, one := range links {
		plain[i] = one.link
	}
	measured := slices.Clone(links)
	ports, err := freePorts(len(links))
	if err != nil {
		return measured
	}
	server, err := serve(plain, ports, false)
	if err != nil {
		return measured
	}
	defer server.Close()
	for i, port := range ports {
		measured[i].Kbps = speed(ctx, port, window)
	}
	return measured
}

func speed(ctx context.Context, port int, window time.Duration) int64 {
	client := through(port, answerTimeout)
	defer client.CloseIdleConnections()
	request, _ := http.NewRequestWithContext(ctx, http.MethodGet, speedURL, nil)
	response, err := client.Do(request)
	if err != nil || response.StatusCode != http.StatusOK {
		return 0
	}
	// Counted from the first byte: how long opening took is the delay's business.
	start := time.Now()
	stop := time.AfterFunc(window, func() { response.Body.Close() })
	defer stop.Stop()
	got, _ := io.Copy(io.Discard, response.Body)
	response.Body.Close()
	return got * 1000 / 1024 / max(1, time.Since(start).Milliseconds())
}

func through(port int, timeout time.Duration) *http.Client {
	proxy := &url.URL{Scheme: "socks5h", Host: net.JoinHostPort("127.0.0.1", strconv.Itoa(port))}
	return &http.Client{Timeout: timeout, Transport: &http.Transport{Proxy: http.ProxyURL(proxy), DisableKeepAlives: true}}
}

// serve starts Xray with one SOCKS port for each link.
func serve(links []shareLink, ports []int, udp bool) (*core.Instance, error) {
	inbounds, outbounds, rules := []object{}, []object{}, []object{}
	for i, link := range links {
		in, out := "in"+strconv.Itoa(i), "out"+strconv.Itoa(i)
		inbounds = append(inbounds, object{"tag": in, "listen": "127.0.0.1", "port": ports[i], "protocol": "socks", "settings": object{"udp": udp}})
		outbounds = append(outbounds, link.outbound(out))
		rules = append(rules, object{"type": "field", "inboundTag": []string{in}, "outboundTag": out})
	}
	text, err := json.Marshal(object{"log": object{"loglevel": "none"}, "inbounds": inbounds, "outbounds": outbounds, "routing": object{"rules": rules}})
	if err != nil {
		return nil, err
	}
	config, err := core.LoadConfig("json", bytes.NewReader(text))
	if err != nil {
		return nil, err
	}
	server, err := core.New(config)
	if err != nil {
		return nil, err
	}
	if err := server.Start(); err != nil {
		server.Close()
		return nil, err
	}
	return server, nil
}

func freePorts(count int) ([]int, error) {
	ports := make([]int, 0, count)
	for range count {
		listener, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			return nil, err
		}
		defer listener.Close()
		ports = append(ports, listener.Addr().(*net.TCPAddr).Port)
	}
	return ports, nil
}

func tell(say func(string), word string, one tested) {
	text, _ := json.Marshal(one)
	say(word + " " + string(text))
}
