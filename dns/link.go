package dns

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
)

// server is one tunnel server: the zone it answers for, and the key that proves an answer is its own.
type server struct {
	Name      string
	Zone      string
	Key       ed25519.PublicKey
	Resolvers []string
}

var zonePattern = regexp.MustCompile(`^([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z0-9-]{2,63}$`)

// sharedProfile is the part of a soar:// link's JSON that a connection needs.
type sharedProfile struct {
	Profile struct {
		Name      string   `json:"name"`
		Resolvers []string `json:"resolvers"`
		Server    struct {
			Domain    string `json:"domain"`
			PublicKey string `json:"public_key"`
		} `json:"server"`
	} `json:"profile"`
}

// parseLink reads a server from a soar:// link, or from a line of "domain key name".
func parseLink(link string) (server, error) {
	link = strings.TrimSpace(link)
	body, isLink := cutPrefixFold(link, "soar://")
	if !isLink {
		fields := strings.Fields(link)
		if len(fields) < 2 {
			return server{}, errors.New("not a soar:// link, nor a domain and a key")
		}
		return newServer(strings.Join(fields[2:], " "), fields[0], fields[1], nil)
	}
	body, _, _ = strings.Cut(body, "#")
	raw, err := decodeBase64(body)
	if err != nil {
		return server{}, fmt.Errorf("the link is damaged: %w", err)
	}
	var shared sharedProfile
	if err := json.Unmarshal(raw, &shared); err != nil {
		return server{}, fmt.Errorf("the link is damaged: %w", err)
	}
	p := shared.Profile
	return newServer(p.Name, p.Server.Domain, p.Server.PublicKey, p.Resolvers)
}

func newServer(name, zone, key string, resolvers []string) (server, error) {
	zone = strings.ToLower(strings.TrimSuffix(strings.TrimSpace(zone), "."))
	if len(zone) > 200 || !zonePattern.MatchString(zone) {
		return server{}, errors.New("the server's domain is not valid")
	}
	raw, err := decodeBase64(key)
	if err != nil || len(raw) != ed25519.PublicKeySize {
		return server{}, errors.New("the server's key is not valid")
	}
	if name == "" {
		name = zone
	}
	return server{Name: name, Zone: zone, Key: raw, Resolvers: resolvers}, nil
}

// decodeBase64 takes both alphabets, padded or not: links are copied out of all sorts of apps.
func decodeBase64(text string) ([]byte, error) {
	text = strings.TrimRight(strings.TrimSpace(text), "=")
	text = strings.NewReplacer("-", "+", "_", "/").Replace(text)
	return base64.RawStdEncoding.DecodeString(text)
}

func cutPrefixFold(s, prefix string) (string, bool) {
	if len(s) >= len(prefix) && strings.EqualFold(s[:len(prefix)], prefix) {
		return s[len(prefix):], true
	}
	return s, false
}
