package dns

import (
	_ "embed"
	"math/rand/v2"
	"strings"
)

//go:embed data/ir.txt
var iranList string

const notProven = "# not proven"

// everywhere answers on most networks while the way abroad is open.
var everywhere = []string{"8.8.8.8", "1.1.1.1", "9.9.9.9", "208.67.222.222"}

// candidates lists the resolvers to try for a server, the likeliest first: those of the network, of the last
// scan and of the link, the large public ones, then those inside the country, which are what is left when the way abroad is cut.
func candidates(cfg config, s server) []string {
	list := usable(cfg.Resolvers)
	if len(list) == 0 {
		list = usable(systemResolvers())
	}
	list = append(list, loadScan(cfg.CacheDir)...)
	list = append(list, s.Resolvers...)
	list = append(list, everywhere...)
	if strings.EqualFold(cfg.Country, "ir") {
		proven, others := iranResolvers()
		// In another order each time, so a second attempt reaches those that the first had no time for.
		rand.Shuffle(len(others), func(i, j int) { others[i], others[j] = others[j], others[i] })
		list = append(append(list, proven...), others...)
	}
	return list
}

func iranResolvers() (proven, others []string) {
	first, second, _ := strings.Cut(iranList, notProven)
	return addresses(first), addresses(second)
}

func addresses(text string) []string {
	var list []string
	for _, line := range strings.Split(text, "\n") {
		if line = strings.TrimSpace(line); line != "" && !strings.HasPrefix(line, "#") {
			list = append(list, line)
		}
	}
	return list
}
