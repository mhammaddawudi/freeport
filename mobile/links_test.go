package main

import (
	"encoding/base64"
	"testing"
)

const id = "b831381d-6324-4d53-ad4f-8cda48b30811"

func TestReadsEveryKindOfLink(t *testing.T) {
	vmess := "vmess://" + base64.StdEncoding.EncodeToString([]byte(`{"add":"v.example","port":"443","id":"`+id+`","net":"ws","path":"/p","host":"h.example","tls":"tls","ps":"Vm one"}`))
	cases := []struct{ link, kind, host, name, network, security string }{
		{"vless://" + id + "@a.example:443?type=ws&security=tls&sni=s.example&path=%2Fx#DE%20one", "vless", "a.example", "DE one", "ws", "tls"},
		{"trojan://p%40ss@[2001:db8::1]:8443?security=tls", "trojan", "2001:db8::1", "2001:db8::1:8443", "tcp", "tls"},
		{vmess, "vmess", "v.example", "Vm one", "ws", "tls"},
		{"ss://" + base64.RawURLEncoding.EncodeToString([]byte("aes-256-gcm:secret")) + "@s.example:8388#S", "shadowsocks", "s.example", "S", "tcp", "none"},
	}
	for _, c := range cases {
		link, ok := parseShareLink(c.link)
		if !ok {
			t.Errorf("%s was refused", c.link)
			continue
		}
		if link.kind != c.kind || link.host != c.host || link.info().Name != c.name || link.network() != c.network || link.security() != c.security {
			t.Errorf("%s was read as %+v", c.link, link)
		}
		if server, err := serve([]shareLink{link}, mustPorts(t, 1), true); err != nil {
			t.Errorf("Xray refused %s: %v", c.link, err)
		} else {
			server.Close()
		}
	}
	if link, _ := parseShareLink(cases[1].link); link.secret != "p@ss" {
		t.Errorf("the password was read as %q", link.secret)
	}
}

func TestRefusesBrokenLinks(t *testing.T) {
	for _, line := range []string{
		"", "https://a.example", "vless://nobody@a.example:443", "vless://" + id + "@a.example:0", "vless://" + id + "@a.example:443?type=quic",
		"vless://" + id + "@a.example:443?security=reality&pbk=short", "ss://" + base64.StdEncoding.EncodeToString([]byte("rc4:x@h:1")), "vmess://####",
	} {
		if link, ok := parseShareLink(line); ok {
			t.Errorf("%q was taken as %+v", line, link)
		}
	}
}

func TestReadsSubscriptionsAndLeavesDoublesOut(t *testing.T) {
	one, two := "trojan://a@a.example:443#1", "trojan://b@b.example:443#2"
	text := base64.StdEncoding.EncodeToString([]byte(one + "\n" + two + "\r\n" + one + "-again\n"))
	if links := parseLinks(text); len(links) != 2 || links[1].raw != two {
		t.Errorf("read %+v", links)
	}
}

func mustPorts(t *testing.T, count int) []int {
	t.Helper()
	ports, err := freePorts(count)
	if err != nil {
		t.Fatal(err)
	}
	return ports
}
