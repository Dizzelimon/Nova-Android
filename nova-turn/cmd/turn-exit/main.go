// Command turn-exit serves SDP and fresh TURN credentials for the paired client.
package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	tunnel "nova-turn"
)

func main() {
	addr := flag.String("listen", ":8443", "HTTPS listen address")
	crt := flag.String("cert", "", "TLS certificate chain")
	key := flag.String("key", "", "TLS private key")
	credentials := flag.String("relay", "", "private JSON file with urls, username and password")
	flag.Parse()
	token := os.Getenv("NOVA_TURN_TOKEN")
	if token == "" || *crt == "" || *key == "" || *credentials == "" {
		log.Fatal("set NOVA_TURN_TOKEN and pass -cert, -key, -relay")
	}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer cancel()
	issue := func(context.Context) (tunnel.Relay, error) {
		var r tunnel.Relay
		b, err := os.ReadFile(*credentials)
		if err != nil {
			return r, err
		}
		err = json.Unmarshal(b, &r)
		return r, err
	}
	server := &http.Server{Addr: *addr, Handler: tunnel.ExitHandler(ctx, token, issue),
		ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 20 * time.Second, WriteTimeout: 25 * time.Second,
		IdleTimeout: 30 * time.Second, MaxHeaderBytes: 16 << 10, TLSConfig: &tls.Config{MinVersion: tls.VersionTLS12}}
	go func() { <-ctx.Done(); server.Close() }()
	if err := server.ListenAndServeTLS(*crt, *key); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
}
