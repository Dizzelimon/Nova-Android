//go:build android && cgo

package main

/*
#cgo LDFLAGS: -landroid
#include <android/multinetwork.h>
*/
import "C"

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"net"
	tunnel "nova-turn"
	"os"
)

func main() {
	input := bufio.NewReaderSize(os.Stdin, 16384)
	line, err := input.ReadSlice('\n')
	var profile struct {
		URL, Token string
		Network    uint64
	}
	if err != nil || json.Unmarshal(line, &profile) != nil || profile.Network == 0 ||
		C.android_setprocnetwork(C.net_handle_t(profile.Network)) != 0 {
		return
	}
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { io.Copy(io.Discard, input); cancel() }()
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return
	}
	fmt.Println("PORT", ln.Addr().(*net.TCPAddr).Port)
	tunnel.ServeStable(ctx, tunnel.Webhook{URL: profile.URL, Token: profile.Token}, ln, func(up bool) {
		if up {
			fmt.Println("UP")
		} else {
			fmt.Println("DOWN")
		}
	})
}
