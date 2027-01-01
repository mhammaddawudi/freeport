package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/url"
	"regexp"
	"slices"
	"strconv"
	"strings"
)

// shareLink is one vless, vmess, trojan or ss link, read as Android reads them (core/configs/ShareLink.kt).
type shareLink struct {
	kind, host string
	port       int
	secret     string
	params     map[string]string
	raw        string
}

// linkInfo is what the app is told about a link; the link itself it has already.
type linkInfo struct {
	Raw  string `json:"raw"`
	Key  string `json:"key"`
	Name string `json:"name"`
	Kind string `json:"kind"`
}

type object = map[string]any

var (
	uuidShape    = regexp.MustCompile(`^[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$`)
	realityKey   = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
	shortID      = regexp.MustCompile(`^[0-9a-fA-F]{0,16}$`)
	networks     = []string{"tcp", "ws", "grpc", "httpupgrade", "xhttp"}
	xhttpModes   = []string{"auto", "packet-up", "stream-up", "stream-one"}
	vmessCiphers = []string{"auto", "aes-128-gcm", "chacha20-poly1305", "none", "zero"}
	fingerprints = []string{"chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq", "random", "randomized"}
	ssMethods    = []string{
		"aes-128-gcm", "aes-256-gcm", "chacha20-poly1305", "chacha20-ietf-poly1305", "xchacha20-poly1305", "xchacha20-ietf-poly1305",
		"2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm", "2022-blake3-chacha20-poly1305",
	}
)

// parseLinks reads every usable link in a text or a base64 subscription, each server once.
func parseLinks(text string) []shareLink {
	if !strings.Contains(text, "://") {
		text = decodeBase64(strings.Join(strings.Fields(text), ""))
	}
	seen := make(map[string]bool)
	var links []shareLink
	for line := range strings.Lines(text) {
		link, ok := parseShareLink(strings.TrimSpace(line))
		if ok && !seen[link.key()] {
			seen[link.key()] = true
			links = append(links, link)
		}
	}
	return links
}

func parseShareLink(line string) (shareLink, bool) {
	scheme, _, _ := strings.Cut(line, "://")
	var link shareLink
	var ok bool
	switch scheme {
	case "vless", "trojan":
		link, ok = parseStandard(line, scheme)
	case "vmess":
		link, ok = parseVmess(line)
	case "ss":
		link, ok = parseShadowsocks(line)
	}
	if !ok {
		return link, false
	}
	link.raw = line
	return link, link.usable()
}

func parseStandard(line, kind string) (shareLink, bool) {
	body, _, _ := strings.Cut(line, "#")
	address, err := url.Parse(strings.ReplaceAll(body, " ", "%20"))
	if err != nil || address.User == nil {
		return shareLink{}, false
	}
	port, _ := strconv.Atoi(address.Port())
	return shareLink{kind: kind, host: address.Hostname(), port: port, secret: unescape(address.User.String()), params: parseQuery(address.RawQuery)}, true
}

func parseVmess(line string) (shareLink, bool) {
	body, _, _ := strings.Cut(strings.TrimPrefix(line, "vmess://"), "#")
	var fields object
	if json.Unmarshal([]byte(decodeBase64(body)), &fields) != nil {
		return shareLink{}, false
	}
	text := func(name string) string {
		switch value := fields[name].(type) {
		case string:
			return value
		case float64:
			return strconv.Itoa(int(value))
		}
		return ""
	}
	params := map[string]string{"type": text("net"), "headerType": text("type"), "name": text("ps")}
	for _, name := range []string{"host", "path", "sni", "alpn", "fp", "aid", "scy"} {
		params[name] = text(name)
	}
	if text("tls") == "tls" {
		params["security"] = "tls"
	}
	if text("net") == "grpc" {
		params["serviceName"] = text("path")
	}
	port, _ := strconv.Atoi(text("port"))
	return shareLink{kind: "vmess", host: text("add"), port: port, secret: text("id"), params: params}, true
}

func parseShadowsocks(line string) (shareLink, bool) {
	body, _, _ := strings.Cut(strings.TrimPrefix(line, "ss://"), "#")
	if strings.Contains(body, "plugin=") {
		return shareLink{}, false
	}
	body, _, _ = strings.Cut(body, "?")
	if !strings.Contains(body, "@") {
		body = decodeBase64(body)
	}
	at := strings.LastIndex(body, "@")
	if at < 0 {
		return shareLink{}, false
	}
	credentials := decodeBase64(body[:at])
	if !strings.Contains(credentials, ":") {
		credentials = unescape(body[:at])
	}
	address, _, _ := strings.Cut(body[at+1:], "/")
	method, password, _ := strings.Cut(credentials, ":")
	colon := strings.LastIndex(address, ":")
	if colon < 0 {
		return shareLink{}, false
	}
	port, _ := strconv.Atoi(address[colon+1:])
	return shareLink{kind: "shadowsocks", host: strings.Trim(address[:colon], "[]"), port: port, secret: password, params: map[string]string{"method": strings.ToLower(method)}}, true
}

func (l shareLink) network() string {
	if kind := l.params["type"]; kind != "" && kind != "raw" {
		return kind
	}
	return "tcp"
}

func (l shareLink) security() string {
	if kind := l.params["security"]; kind != "" && kind != "false" {
		return kind
	}
	return "none"
}

// key is the same for two links to the same server, whatever their names.
func (l shareLink) key() string {
	parts := []string{l.kind, strings.ToLower(l.host), strconv.Itoa(l.port), l.secret, l.network(), l.security(), l.params["path"], l.params["sni"], l.params["serviceName"]}
	sum := sha256.Sum256([]byte(strings.Join(parts, "|")))
	return hex.EncodeToString(sum[:8])
}

func (l shareLink) info() linkInfo {
	_, name, _ := strings.Cut(l.raw, "#")
	name = strings.TrimSpace(unescape(name))
	if name == "" {
		name = strings.TrimSpace(l.params["name"])
	}
	if name == "" {
		name = l.host + ":" + strconv.Itoa(l.port)
	}
	if letters := []rune(name); len(letters) > 60 {
		name = string(letters[:60])
	}
	return linkInfo{Raw: l.raw, Key: l.key(), Name: name, Kind: l.kind}
}

func (l shareLink) usable() bool {
	if l.port < 1 || l.port > 65535 || l.host == "" || strings.Contains(l.host, " ") || !slices.Contains(networks, l.network()) {
		return false
	}
	switch l.security() {
	case "none", "tls":
	case "reality":
		if !realityKey.MatchString(l.params["pbk"]) || !shortID.MatchString(l.params["sid"]) {
			return false
		}
	default:
		return false
	}
	switch l.kind {
	case "vless":
		return uuidShape.MatchString(l.secret) && (l.params["flow"] == "" || l.params["flow"] == "xtls-rprx-vision")
	case "vmess":
		return uuidShape.MatchString(l.secret)
	case "shadowsocks":
		return l.secret != "" && slices.Contains(ssMethods, l.params["method"])
	}
	return l.secret != ""
}

// outbound is the link as Xray's configuration has it.
func (l shareLink) outbound(tag string) object {
	server := object{"address": l.host, "port": l.port}
	var settings object
	switch l.kind {
	case "vless":
		user := object{"id": l.secret, "encryption": or(l.params["encryption"], "none")}
		if flow := l.params["flow"]; flow != "" {
			user["flow"] = flow
		}
		server["users"] = []object{user}
		settings = object{"vnext": []object{server}}
	case "vmess":
		alterID, _ := strconv.Atoi(l.params["aid"])
		server["users"] = []object{{"id": l.secret, "alterId": alterID, "security": oneOf(l.params["scy"], vmessCiphers, "auto")}}
		settings = object{"vnext": []object{server}}
	case "shadowsocks":
		server["method"] = l.params["method"]
		fallthrough
	default:
		server["password"] = l.secret
		settings = object{"servers": []object{server}}
	}
	return object{"tag": tag, "protocol": l.kind, "settings": settings, "streamSettings": l.stream()}
}

func (l shareLink) stream() object {
	stream := object{"network": l.network(), "security": l.security()}
	host, path := l.params["host"], or(l.params["path"], "/")
	hosted := func(settings object) object {
		if host != "" {
			settings["host"] = host
		}
		return settings
	}
	switch l.network() {
	case "ws":
		stream["wsSettings"] = hosted(object{"path": path})
	case "httpupgrade":
		stream["httpupgradeSettings"] = hosted(object{"path": path})
	case "grpc":
		stream["grpcSettings"] = object{"serviceName": l.params["serviceName"], "multiMode": l.params["mode"] == "multi"}
	case "xhttp":
		settings := hosted(object{"path": path, "mode": oneOf(l.params["mode"], xhttpModes, "auto")})
		var extra object
		if json.Unmarshal([]byte(l.params["extra"]), &extra) == nil && extra != nil {
			settings["extra"] = extra
		}
		stream["xhttpSettings"] = settings
	case "tcp":
		stream["network"] = "raw"
		if l.params["headerType"] == "http" {
			request := object{"path": []string{path}}
			if host != "" {
				request["headers"] = object{"Host": strings.Split(host, ",")}
			}
			stream["rawSettings"] = object{"header": object{"type": "http", "request": request}}
		}
	}
	first, _, _ := strings.Cut(host, ",")
	tls := object{"serverName": or(l.params["sni"], or(first, l.host)), "fingerprint": oneOf(l.params["fp"], fingerprints, "chrome")}
	switch l.security() {
	case "tls":
		if alpn := l.params["alpn"]; alpn != "" {
			tls["alpn"] = strings.Split(alpn, ",")
		}
		stream["tlsSettings"] = tls
	case "reality":
		tls["publicKey"], tls["shortId"], tls["spiderX"] = l.params["pbk"], l.params["sid"], or(l.params["spx"], "/")
		stream["realitySettings"] = tls
	}
	return stream
}

func or(value, otherwise string) string {
	if value == "" {
		return otherwise
	}
	return value
}

func oneOf(value string, known []string, otherwise string) string {
	if slices.Contains(known, value) {
		return value
	}
	return otherwise
}

func parseQuery(raw string) map[string]string {
	params := make(map[string]string)
	for pair := range strings.SplitSeq(raw, "&") {
		if name, value, found := strings.Cut(pair, "="); found {
			params[unescape(name)] = unescape(value)
		}
	}
	return params
}

// unescape leaves a plus sign as it is: these links mean it.
func unescape(text string) string {
	if plain, err := url.PathUnescape(text); err == nil {
		return plain
	}
	return text
}

// decodeBase64 takes either alphabet, padded or not; an answer that is not text is no answer.
func decodeBase64(text string) string {
	text = strings.TrimRight(strings.NewReplacer("-", "+", "_", "/").Replace(strings.TrimSpace(text)), "=")
	data, err := base64.RawStdEncoding.DecodeString(text)
	if err != nil {
		return ""
	}
	return strings.ToValidUTF8(string(data), "")
}
