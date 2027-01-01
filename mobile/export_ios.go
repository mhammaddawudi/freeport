//go:build ios

package main

// #include <stdint.h>
// #include <stdlib.h>
import "C"

import (
	"encoding/json"
	"fmt"
	"os"
	"runtime/debug"
)

// FreeportRun starts a carrier inside the calling process: settings are read from one pipe, log lines written to the
// other. It returns at once; the work ends when the first pipe is closed, and the second is closed once it has ended.
//
//export FreeportRun
func FreeportRun(name *C.char, input, output C.int32_t) {
	carrier := C.GoString(name)
	in, out := os.NewFile(uintptr(input), "settings"), os.NewFile(uintptr(output), "log")
	go func() {
		defer in.Close()
		defer out.Close()
		defer func() {
			// Nothing here is worth the whole app.
			if fault := recover(); fault != nil {
				fmt.Fprintf(out, "[-] %s: %v\n", carrier, fault)
			}
		}()
		run(carrier, in, out)
	}()
}

// FreeportMemoryLimit keeps Go's own memory near limit bytes, for the tunnel extension, which iOS ends at 50 MB.
//
//export FreeportMemoryLimit
func FreeportMemoryLimit(limit C.int64_t) {
	debug.SetMemoryLimit(int64(limit))
	debug.SetGCPercent(30)
}

// FreeportLinks reads the configs in a text as a JSON list; the caller frees it.
//
//export FreeportLinks
func FreeportLinks(text *C.char) *C.char {
	found := []linkInfo{}
	for _, link := range parseLinks(C.GoString(text)) {
		found = append(found, link.info())
	}
	answer, _ := json.Marshal(found)
	return C.CString(string(answer))
}
