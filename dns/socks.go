package dns

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"strconv"
	"time"
)

const (
	dialLimit  = 45 * time.Second
	greetLimit = 10 * time.Second

	replyOK          = 0
	replyFailed      = 1
	replyUnsupported = 7
)

type dialer func(ctx context.Context, addr string) (net.Conn, error)

// serveSocks answers SOCKS5 CONNECT without a password. Names go to the server as they are, so nothing is looked up on this side.
func serveSocks(ctx context.Context, listener net.Listener, dial dialer, names *resolver) error {
	stop := context.AfterFunc(ctx, func() { listener.Close() })
	defer stop()
	for {
		conn, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return ctx.Err()
			}
			var temporary net.Error
			if errors.As(err, &temporary) && temporary.Timeout() {
				continue
			}
			return err
		}
		go handleSocks(ctx, conn, dial, names)
	}
}

func handleSocks(ctx context.Context, conn net.Conn, dial dialer, names *resolver) {
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(greetLimit))
	host, port, err := greet(conn)
	if err != nil {
		return
	}
	_ = conn.SetDeadline(time.Time{})
	// Public servers let only web ports out, so a DNS lookup is carried as HTTPS.
	if port == 53 && names != nil {
		if reply(conn, replyOK) == nil {
			names.serve(ctx, conn)
		}
		return
	}
	limited, cancel := context.WithTimeout(ctx, dialLimit)
	far, err := dial(limited, net.JoinHostPort(host, strconv.Itoa(port)))
	cancel()
	if err != nil {
		_ = reply(conn, replyFailed)
		return
	}
	defer far.Close()
	if reply(conn, replyOK) != nil {
		return
	}
	relay(conn, far)
}

// greet reads the method list and the request, and returns where the program wants to go.
func greet(conn net.Conn) (string, int, error) {
	var head [2]byte
	if _, err := io.ReadFull(conn, head[:]); err != nil {
		return "", 0, err
	}
	if head[0] != 5 {
		return "", 0, errors.New("not SOCKS5")
	}
	if _, err := io.CopyN(io.Discard, conn, int64(head[1])); err != nil {
		return "", 0, err
	}
	if _, err := conn.Write([]byte{5, 0}); err != nil {
		return "", 0, err
	}
	var request [4]byte
	if _, err := io.ReadFull(conn, request[:]); err != nil {
		return "", 0, err
	}
	size := 0
	switch request[3] {
	case 1:
		size = net.IPv4len
	case 4:
		size = net.IPv6len
	case 3:
		var length [1]byte
		if _, err := io.ReadFull(conn, length[:]); err != nil {
			return "", 0, err
		}
		size = int(length[0])
	default:
		return "", 0, errors.New("unknown address type")
	}
	rest := make([]byte, size+2)
	if _, err := io.ReadFull(conn, rest); err != nil {
		return "", 0, err
	}
	if request[1] != 1 {
		_ = reply(conn, replyUnsupported)
		return "", 0, errors.New("only CONNECT is carried")
	}
	host := string(rest[:size])
	if request[3] != 3 {
		host = net.IP(rest[:size]).String()
	}
	return host, int(binary.BigEndian.Uint16(rest[size:])), nil
}

func reply(conn net.Conn, code byte) error {
	_, err := conn.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
	return err
}

// relay copies both ways, and passes on the end of one direction without cutting the other.
func relay(near, far net.Conn) {
	done := make(chan struct{}, 2)
	copyTo := func(to, from net.Conn) {
		_, err := io.Copy(to, from)
		if half, ok := to.(interface{ CloseWrite() error }); ok && err == nil {
			_ = half.CloseWrite()
		} else {
			to.Close()
			from.Close()
		}
		done <- struct{}{}
	}
	go copyTo(far, near)
	go copyTo(near, far)
	<-done
	<-done
}
