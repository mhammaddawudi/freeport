// Command freeport-dns is the DNS tunnel as a program of its own; see package dns.
package main

import (
	"context"
	"errors"
	"fmt"
	"os"

	"github.com/mhammaddawudi/freeport/dns"
)

func main() {
	if err := dns.Run(os.Stdin, os.Stdout); err != nil && !errors.Is(err, context.Canceled) {
		fmt.Println("[-] dns:", err)
		os.Exit(1)
	}
}
