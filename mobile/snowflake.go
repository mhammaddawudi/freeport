package main

import (
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net"
	"strings"
	"sync"

	pt "gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/goptlib"
	"gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/ptutil/safelog"
	snowflake "gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/snowflake/v2/client/lib"
)

type snowflakeSettings struct {
	Listen string `json:"listen"`
}

// runSnowflake serves Tor's way in through volunteers' browsers as a SOCKS proxy; the bridge line's arguments come
// with each connection, as Tor's transports have them.
func runSnowflake(ctx context.Context, settings []byte, say func(string)) error {
	var wanted snowflakeSettings
	if err := json.Unmarshal(settings, &wanted); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	// The scrubber takes addresses out of what goes into the log.
	log.SetOutput(&safelog.LogScrubber{Output: lines(say)})
	defer log.SetOutput(io.Discard)
	listener, err := pt.ListenSocks("tcp", wanted.Listen)
	if err != nil {
		return err
	}
	defer context.AfterFunc(ctx, func() { listener.Close() })()
	say("ready")
	var open sync.WaitGroup
	defer open.Wait()
	for {
		client, err := listener.AcceptSocks()
		if ctx.Err() != nil {
			return ctx.Err()
		}
		if err != nil {
			if failure, ok := err.(net.Error); ok && failure.Timeout() {
				continue
			}
			return err
		}
		open.Go(func() {
			defer client.Close()
			if err := carrySnowflake(ctx, client); err != nil && ctx.Err() == nil {
				say(fmt.Sprintf("[-] snowflake: %v", err))
			}
		})
	}
}

func carrySnowflake(ctx context.Context, client *pt.SocksConn) error {
	argument := func(name string) string { value, _ := client.Req.Args.Get(name); return strings.TrimSpace(value) }
	transport, err := snowflake.NewSnowflakeClient(snowflake.ClientConfig{
		BrokerURL:         argument("url"),
		FrontDomains:      strings.Split(argument("fronts"), ","),
		ICEAddresses:      strings.Split(argument("ice"), ","),
		UTLSClientID:      argument("utls-imitate"),
		BridgeFingerprint: argument("fingerprint"),
		Max:               1,
	})
	if err != nil {
		client.Reject()
		return err
	}
	if err := client.Grant(&net.TCPAddr{IP: net.IPv4zero}); err != nil {
		return err
	}
	flake, err := transport.Dial()
	if err != nil {
		return err
	}
	defer flake.Close()
	ended := make(chan struct{}, 2)
	pass := func(to io.Writer, from io.Reader) { _, _ = io.Copy(to, from); ended <- struct{}{} }
	go pass(client, flake)
	go pass(flake, client)
	select {
	case <-ended:
	case <-ctx.Done():
	}
	return nil
}

// lines hands each write on as one log line.
type lines func(string)

func (l lines) Write(text []byte) (int, error) {
	l("[*] snowflake: " + strings.TrimSpace(string(text)))
	return len(text), nil
}
