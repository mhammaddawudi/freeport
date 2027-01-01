package dns

import (
	"crypto/sha256"
	"encoding/hex"
	"os"
	"path/filepath"
	"strings"
)

const cachedResolvers = 64

// cache remembers which resolvers carried a server, so the next start does not search again.
type cache struct{ path string }

func newCache(dir, zone string) *cache {
	if dir == "" {
		return &cache{}
	}
	sum := sha256.Sum256([]byte(zone))
	return &cache{path: filepath.Join(dir, "resolvers-"+hex.EncodeToString(sum[:6])+".txt")}
}

func (c *cache) Load() []string {
	if c.path == "" {
		return nil
	}
	raw, err := os.ReadFile(c.path)
	if err != nil {
		return nil
	}
	return strings.Fields(string(raw))
}

// Store keeps the newest ones first and older ones after them: another network may need those again.
func (c *cache) Store(good []string) {
	if c.path == "" || len(good) == 0 {
		return
	}
	seen := make(map[string]bool)
	var all []string
	for _, r := range append(append([]string{}, good...), c.Load()...) {
		if !seen[r] && len(all) < cachedResolvers {
			seen[r] = true
			all = append(all, r)
		}
	}
	staging := c.path + ".new"
	if os.WriteFile(staging, []byte(strings.Join(all, "\n")+"\n"), 0o600) == nil {
		_ = os.Rename(staging, c.path)
	}
}
