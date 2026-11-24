// Command turn-client prints the loopback SOCKS address, or a blank line when withdrawn.
package main

import (
	"context"
	"flag"
	"fmt"
	"log"
	"os"
	"os/signal"
	"syscall"

	tunnel "nova-turn"
)

func main() {
	endpoint := flag.String("endpoint", "", "HTTPS signaling endpoint")
	flag.Parse()
	token := os.Getenv("NOVA_TURN_TOKEN")
	if token == "" || *endpoint == "" {
		log.Fatal("set NOVA_TURN_TOKEN and pass -endpoint")
	}
	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	err := tunnel.Run(ctx, tunnel.Webhook{URL: *endpoint, Token: token}, func(addr string) { fmt.Println(addr) })
	if ctx.Err() == nil && err != nil {
		log.Fatal(err)
	}
}
