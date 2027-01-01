package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/xtls/xray-core/core"

	_ "github.com/xtls/xray-core/proxy/shadowsocks"
)

// shadowsocksServer carries for real, on this machine, so the whole way is tested without the internet.
func shadowsocksServer(t *testing.T) string {
	t.Helper()
	port := mustPorts(t, 1)[0]
	text := fmt.Sprintf(`{"log":{"loglevel":"none"},"inbounds":[{"listen":"127.0.0.1","port":%d,"protocol":"shadowsocks","settings":{"method":"aes-256-gcm","password":"secret"}}],"outbounds":[{"protocol":"freedom"}]}`, port)
	config, err := core.LoadConfig("json", strings.NewReader(text))
	if err != nil {
		t.Fatal(err)
	}
	server, err := core.New(config)
	if err != nil {
		t.Fatal(err)
	}
	if err := server.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { server.Close() })
	return fmt.Sprintf("ss://%s@127.0.0.1:%d#Mine", base64.RawURLEncoding.EncodeToString([]byte("aes-256-gcm:secret")), port)
}

func site(t *testing.T) {
	t.Helper()
	pages := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/speed" {
			_, _ = w.Write(make([]byte, 2<<20))
			return
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	t.Cleanup(pages.Close)
	answer, speed := answerURL, speedURL
	answerURL, speedURL = pages.URL+"/204", pages.URL+"/speed"
	t.Cleanup(func() { answerURL, speedURL = answer, speed })
}

func dead(t *testing.T) string {
	return fmt.Sprintf("trojan://x@127.0.0.1:%d#dead", mustPorts(t, 1)[0])
}

func TestSieveKeepsWhatCarries(t *testing.T) {
	site(t)
	good := shadowsocksServer(t)
	settings, _ := json.Marshal(sieveSettings{Text: dead(t) + "\n" + good, Knock: 10, Healthy: 5, Speed: 2, Seconds: 30})
	var said []string
	if err := runSieve(context.Background(), settings, func(line string) { said = append(said, line) }); err != nil {
		t.Fatal(err)
	}
	all := strings.Join(said, "\n")
	if !strings.Contains(all, "open 1\n") || !strings.Contains(all, "works 1\n") || !strings.HasSuffix(all, "done") {
		t.Errorf("it said\n%s", all)
	}
	var last tested
	if err := json.Unmarshal([]byte(strings.TrimPrefix(said[len(said)-2], "result ")), &last); err != nil || last.Raw != good || last.Kbps == 0 {
		t.Errorf("the last result was %+v, %v", last, err)
	}
}

func TestConfigsServeThroughTheFirstThatCarries(t *testing.T) {
	site(t)
	good, port := shadowsocksServer(t), mustPorts(t, 1)[0]
	settings, _ := json.Marshal(configsSettings{Links: []string{dead(t), good}, Port: port})
	ctx, cancel := context.WithCancel(context.Background())
	ready, ended := make(chan struct{}), make(chan error, 1)
	var once sync.Once
	go func() {
		ended <- runConfigs(ctx, settings, func(line string) {
			if line == "ready" {
				once.Do(func() { close(ready) })
			}
		})
	}()
	select {
	case <-ready:
	case err := <-ended:
		t.Fatalf("it ended: %v", err)
	case <-time.After(20 * time.Second):
		t.Fatal("it was never ready")
	}
	if _, err := through(port, 5*time.Second).Get(answerURL); err != nil {
		t.Errorf("nothing came through: %v", err)
	}
	cancel()
	if err := <-ended; err != nil {
		t.Errorf("it ended with %v", err)
	}
	if _, err := through(port, time.Second).Get(answerURL); err == nil {
		t.Error("the port is still served")
	}
}

func TestConfigsGiveUpWhenNoneCarries(t *testing.T) {
	site(t)
	settings, _ := json.Marshal(configsSettings{Links: []string{dead(t)}, Port: mustPorts(t, 1)[0]})
	if err := runConfigs(context.Background(), settings, func(string) {}); err == nil {
		t.Error("it did not say so")
	}
}
