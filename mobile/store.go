//go:build !ios

package main

import (
	"context"
	"encoding/json"
	"fmt"

	"github.com/Psiphon-Labs/psiphon-tunnel-core/psiphon"
)

func init() { carriers["psiphon-store"] = storePsiphon }

// storePsiphon writes the store Psiphon would make of its server list on its first run. That takes it several seconds,
// in which it tries no server, so the apps ship the store ready made (scripts/build-psiphon-store.sh).
func storePsiphon(ctx context.Context, settings []byte, _ func(string)) error {
	var wanted psiphonSettings
	if err := json.Unmarshal(settings, &wanted); err != nil {
		return fmt.Errorf("the settings are damaged: %w", err)
	}
	config, err := psiphon.LoadConfig(wanted.Config)
	if err != nil {
		return err
	}
	if err := config.Commit(false); err != nil {
		return err
	}
	if err := psiphon.OpenDataStore(config); err != nil {
		return err
	}
	defer psiphon.CloseDataStore()
	return psiphon.ImportEmbeddedServerEntries(context.WithoutCancel(ctx), config, wanted.Servers, "")
}
