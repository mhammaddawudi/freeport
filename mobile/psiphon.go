package main

import (
	"context"
	"encoding/json"
	"fmt"
	"sync"

	"github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon"
)

type psiphonSettings struct {
	Config  json.RawMessage `json:"config"`  // Psiphon's own configuration
	Servers string          `json:"servers"` // the file of its signed server list
	DNS     []string        `json:"dns"`     // the phone's resolvers, which Go cannot ask iOS for
}

type phone struct{ resolvers []string }

func (p phone) GetDNSServers() []string { return p.resolvers }

// Psiphon keeps its store and its notices once per process, so one client has to be gone before the next starts.
var onePsiphon sync.Mutex

// runPsiphon passes Psiphon's notices on as they are: one JSON object a line.
func runPsiphon(ctx context.Context, settings []byte, say func(string)) error {
	var wanted psiphonSettings
	if err := json.Unmarshal(settings, &wanted); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	onePsiphon.Lock()
	defer onePsiphon.Unlock()
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if err := psiphon.SetNoticeWriter(psiphon.NewNoticeReceiver(func(notice []byte) { say(string(notice)) })); err != nil {
		return err
	}
	defer psiphon.ResetNoticeWriter()
	config, err := psiphon.LoadConfig(wanted.Config)
	if err != nil {
		return err
	}
	if len(wanted.DNS) > 0 {
		config.DNSServerGetter = phone{wanted.DNS}
	}
	if err := config.Commit(true); err != nil {
		return err
	}
	if err := psiphon.OpenDataStore(config); err != nil {
		return err
	}
	defer psiphon.CloseDataStore()

	var importing sync.WaitGroup
	defer importing.Wait()
	importing.Go(func() {
		if err := psiphon.ImportEmbeddedServerEntries(ctx, config, wanted.Servers, ""); err != nil && ctx.Err() == nil {
			say(fmt.Sprintf("[-] psiphon: its server list could not be read: %v", err))
		}
	})
	if !psiphon.HasServerEntries() {
		importing.Wait()
	}
	controller, err := psiphon.NewController(config)
	if err != nil {
		return err
	}
	controller.Run(ctx)
	return ctx.Err()
}
