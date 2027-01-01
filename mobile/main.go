// Command mobile holds the carriers written in Go for the iPhone, where an app may start no other program: the DNS
// tunnel, Xray, Psiphon and Snowflake. They share one library because a process can hold only one Go runtime.
//
// Each run takes one line of JSON settings, answers with log lines, and ends when its input closes. As a program of
// its own (mobile <carrier>) it does the same over standard input and output, which is how it is tested on a Mac.
package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"sync"

	"github.com/mhammaddawudi/freeport/dns"
)

// A carrier works until ctx ends, and says "ready" once it carries.
type carrier func(ctx context.Context, settings []byte, say func(string)) error

var carriers = map[string]carrier{"configs": runConfigs, "sieve": runSieve, "psiphon": runPsiphon, "snowflake": runSnowflake}

func main() {
	if len(os.Args) != 2 {
		fmt.Fprintln(os.Stderr, "usage: mobile dns|configs|sieve|psiphon|snowflake")
		os.Exit(2)
	}
	if !run(os.Args[1], os.Stdin, os.Stdout) {
		os.Exit(1)
	}
}

// run carries until in is closed or the carrier gives up; it reports why on out.
func run(name string, in io.Reader, out io.Writer) bool {
	var err error
	if name == "dns" {
		err = dns.Run(in, out)
	} else {
		err = follow(name, in, out)
	}
	if err != nil && !errors.Is(err, context.Canceled) {
		fmt.Fprintf(out, "[-] %s: %v\n", name, err)
		return false
	}
	return true
}

func follow(name string, in io.Reader, out io.Writer) error {
	work, known := carriers[name]
	if !known {
		return errors.New("there is no such carrier")
	}
	input := bufio.NewReader(in)
	settings, err := input.ReadBytes('\n')
	if err != nil && len(settings) == 0 {
		return fmt.Errorf("no settings: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() {
		_, _ = io.Copy(io.Discard, input)
		cancel()
	}()
	var lock sync.Mutex
	return work(ctx, settings, func(line string) {
		lock.Lock()
		defer lock.Unlock()
		fmt.Fprintln(out, line)
	})
}
