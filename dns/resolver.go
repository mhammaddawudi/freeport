package dns

import (
	"bytes"
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"net"
	"net/http"
	"time"
)

const (
	lookupURL     = "https://1.1.1.1/dns-query"
	lookupLimit   = 20 * time.Second
	largestAnswer = 65535
)

// resolver answers DNS over TCP by asking over HTTPS through the tunnel.
type resolver struct{ web *http.Client }

func newResolver(dial dialer) *resolver {
	return &resolver{web: &http.Client{
		Timeout: lookupLimit,
		Transport: &http.Transport{
			DialContext:       func(ctx context.Context, _, addr string) (net.Conn, error) { return dial(ctx, addr) },
			ForceAttemptHTTP2: true,
			IdleConnTimeout:   60 * time.Second,
		},
	}}
}

// serve handles one DNS-over-TCP connection: each message is led by its length.
func (r *resolver) serve(ctx context.Context, conn net.Conn) {
	for {
		_ = conn.SetReadDeadline(time.Now().Add(lookupLimit))
		var length [2]byte
		if _, err := io.ReadFull(conn, length[:]); err != nil {
			return
		}
		question := make([]byte, binary.BigEndian.Uint16(length[:]))
		if _, err := io.ReadFull(conn, question); err != nil {
			return
		}
		answer, err := r.ask(ctx, question)
		if err != nil {
			return
		}
		framed := binary.BigEndian.AppendUint16(make([]byte, 0, len(answer)+2), uint16(len(answer)))
		if _, err := conn.Write(append(framed, answer...)); err != nil {
			return
		}
	}
}

func (r *resolver) ask(ctx context.Context, question []byte) ([]byte, error) {
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, lookupURL, bytes.NewReader(question))
	if err != nil {
		return nil, err
	}
	request.Header.Set("Content-Type", "application/dns-message")
	request.Header.Set("Accept", "application/dns-message")
	response, err := r.web.Do(request)
	if err != nil {
		return nil, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("lookup answered %d", response.StatusCode)
	}
	return io.ReadAll(io.LimitReader(response.Body, largestAnswer))
}
